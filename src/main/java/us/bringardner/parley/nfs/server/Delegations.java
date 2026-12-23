/**
 * <PRE>
 *
 * Copyright Tony Bringardner 1998, 2026 <A href="http://bringardner.com/tony">Tony Bringardner</A>
 *
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       <A href="http://www.apache.org/licenses/LICENSE-2.0">http://www.apache.org/licenses/LICENSE-2.0</A>
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *  </PRE>
 *
 *
 *	@author Tony Bringardner
 *
 *
 */
package us.bringardner.parley.nfs.server;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import us.bringardner.parley.core.NamedExecutors;
import us.bringardner.parley.core.hub.Hub;
import us.bringardner.parley.core.hub.HubConnection;
import us.bringardner.parley.core.hub.HubProcessor;
import us.bringardner.parley.core.hub.Hubs;
import us.bringardner.parley.net.nio.FrameHubDecoder;
import us.bringardner.parley.net.nio.INioConnection;
import us.bringardner.parley.nfs.protocol.Nfs4;
import us.bringardner.parley.nfs.protocol.Nfs4Errors;
import us.bringardner.parley.nfs.rpc.RecordMarkingDecoder;
import us.bringardner.parley.nfs.rpc.AuthSys;
import us.bringardner.parley.nfs.rpc.Rpc;
import us.bringardner.parley.nfs.rpc.XdrDecoder;
import us.bringardner.parley.nfs.rpc.XdrEncoder;
import us.bringardner.parley.nfs.server.StateManager.ClientRecord;
import us.bringardner.parley.nfs.server.StateManager.DelegationState;

/**
 * The server's calls to its clients (RFC 7530 section 20): CB_NULL to find out that a client's callback
 * address works, and CB_RECALL to take a delegation back. They go over a {@link Hub}, a
 * connection for each call, in a thread of their own, so a client that doesn't answer holds up nobody
 * (decisions D44 to D47 and D56).
 * <p>
 * A callback address is used only when it names the host the client's SETCLIENTID came from (D56): the
 * address is the client's to give, and a server that called any address would be a way to reach hosts the
 * client can't.
 */
public class Delegations implements Closeable {

	/** How long a callback may take, to connect and to answer */
	public static final long CALL_TIMEOUT = 5000;
	private static final int RECORD_LIMIT = 64*1024;

	private final NfsServer server;
	private final Hub hub;
	private final ExecutorService executor;
	private final AtomicInteger xids = new AtomicInteger((int) System.nanoTime());
	/** the calls on back channels waiting for their reply, by xid */
	private final Map<Integer, CompletableFuture<byte[]>> backPending = new ConcurrentHashMap<Integer, CompletableFuture<byte[]>>();

	/** one thread, so a folder's changes reach a client in the order they were made */
	private final ExecutorService notifier;

	public Delegations(NfsServer server) {
		this.server = server;
		notifier = NamedExecutors.singleThread(server.getName()+"-notify");
		hub = Hubs.create(null);
		executor = NamedExecutors.cached(server.getName()+"-callback");
	}

	/** Find out in a thread of its own whether the client's callback address answers; {@code cbUp} says. */
	public void probe(ClientRecord c) {
		c.cbUp = false;
		if( c.cbProgram == 0 ) {
			return;
		}
		executor.execute(() -> {
			try {
				call(c, Nfs4.CB_NULL, new XdrEncoder());
				c.cbUp = true;
				server.logDebug(() -> "callback path of client "+c+" is up");
			} catch (Exception e) {
				c.cbUp = false;
				server.logInfo("Client "+c+" has no working callback address ("+c.cbNetid+" "+c.cbAddr+"): "+e.getMessage()
					+"; it gets no delegations");
			}
		});
	}

	/** A REPLY message arrived on a connection: the answer to a call over a back channel. */
	void backReply(int xid, byte[] message) {
		CompletableFuture<byte[]> f = backPending.remove(xid);
		if( f != null ) {
			f.complete(message);
		}
	}

	/**
	 * Try the back channel of a session (RFC 8881 section 20.9: CB_SEQUENCE alone) in a thread of its own; {@code cbUp}
	 * of its client says whether it works.
	 */
	public void probe(Session s) {
		ClientRecord c = s.getClient();
		c.cbUp = false;
		executor.execute(() -> {
			try {
				callBack(s, new XdrEncoder(), 0);
				c.backSession = s;
				c.cbUp = true;
				server.logDebug(() -> "back channel of client "+c+" is up");
			} catch (Exception e) {
				c.cbUp = false;
				server.logInfo("Client "+c+" has no working back channel: "+e.getMessage()+"; it gets no delegations");
			}
		});
	}

	/**
	 * CB_COMPOUND over the connection bound to a session's back channel: CB_SEQUENCE and then ops.
	 * @param ops the operations after CB_SEQUENCE
	 * @param count how many there are
	 * @return the results after CB_SEQUENCE's
	 */
	private XdrDecoder callBack(Session s, XdrEncoder ops, int count) throws Exception {
		INioConnection connection = s.getBackConnection();
		if( connection == null ) {
			throw new IllegalStateException("no connection is bound for callbacks");
		}
		synchronized (s.getBackLock()) {
			int seq = s.nextBackSeq();
			XdrEncoder args = new XdrEncoder(128);
			args.writeString("").writeInt(1).writeInt(0).writeInt(count+1);
			args.writeInt(Nfs4.OP_CB_SEQUENCE).writeFixedOpaque(s.getId()).writeInt(seq).writeInt(0).writeInt(0).writeBoolean(false).writeInt(0);
			args.write(ops);
			int xid = xids.incrementAndGet();
			XdrEncoder e = new XdrEncoder(128);
			e.writeInt(0);
			e.writeInt(xid).writeInt(Rpc.CALL).writeInt(Rpc.RPC_VERSION).writeUnsignedInt(s.getCbProgram())
				.writeInt(Nfs4.NFS4_CALLBACK_VERSION).writeInt(Nfs4.CB_COMPOUND);
			e.writeInt(Rpc.AUTH_SYS).writeOpaque(new AuthSys((int) System.currentTimeMillis(), "parley-nfs", 0, 0, new long[0]).encode());
			e.writeInt(Rpc.AUTH_NONE).writeOpaque(new byte[0]);
			e.write(args);
			Rpc.finishRecord(e);
			CompletableFuture<byte[]> reply = new CompletableFuture<byte[]>();
			backPending.put(xid, reply);
			try {
				connection.write(ByteBuffer.wrap(e.array(), 0, e.size()));
				XdrDecoder in = new XdrDecoder(reply.get(CALL_TIMEOUT, TimeUnit.MILLISECONDS));
				if( in.readInt() != xid || in.readInt() != Rpc.REPLY ) {
					throw new IllegalStateException("not the reply to the call");
				}
				if( in.readInt() != Rpc.MSG_ACCEPTED ) {
					throw new IllegalStateException("the call was denied");
				}
				in.readInt();
				in.readOpaque(Rpc.MAX_AUTH_BYTES);
				int accept = in.readInt();
				if( accept != Rpc.SUCCESS ) {
					throw new IllegalStateException("accept status "+accept);
				}
				int status = in.readInt();
				in.readOpaque(1024);
				int results = in.readInt();
				if( results < 1 ) {
					throw new IllegalStateException("CB_COMPOUND answered "+status+" with no results");
				}
				int op = in.readInt();
				int seqStatus = in.readInt();
				if( op != Nfs4.OP_CB_SEQUENCE || seqStatus != Nfs4.NFS4_OK ) {
					throw new IllegalStateException("CB_SEQUENCE answered "+seqStatus+" ("+Nfs4Errors.describe(seqStatus)+")");
				}
				in.readFixedOpaque(Nfs4.NFS4_SESSIONID_SIZE);
				for (int i = 0; i < 4; i++) {
					in.readInt();
				}
				s.backSeqUsed();
				return in;
			} finally {
				backPending.remove(xid);
			}
		}
	}

	/**
	 * A folder changed: tell the other clients that hold a directory delegation of it (CB_NOTIFY, RFC 8881 section 20.4),
	 * in a thread of its own and in the order the changes were made. A client that can't be told loses the delegation.
	 * @param by the client that made the change, which isn't told (null: not an NFSv4.1 client)
	 * @param type NOTIFY4_REMOVE_ENTRY, NOTIFY4_ADD_ENTRY or NOTIFY4_RENAME_ENTRY
	 * @param newName the new name, for a rename
	 */
	public void directoryChanged(Node dir, ClientRecord by, int type, String name, String newName) {
		List<DelegationState> holders = server.getStateManager().directoryDelegations(dir, by);
		if( holders.isEmpty() ) {
			return;
		}
		XdrEncoder vals = new XdrEncoder(64);
		if( type == Nfs4.NOTIFY4_REMOVE_ENTRY ) {
			removeEntry(vals, name);
		} else if( type == Nfs4.NOTIFY4_ADD_ENTRY ) {
			addEntry(vals, name);
		} else {
			removeEntry(vals, name);
			addEntry(vals, newName);
		}
		byte[] values = java.util.Arrays.copyOf(vals.array(), vals.size());
		byte[] fh = dir.getExport().toHandle(dir);
		try {
			notifier.execute(() -> {
				for (DelegationState d : holders) {
					ClientRecord c = d.getClient();
					Session s = c.backSession;
					try {
						if( s == null ) {
							throw new IllegalStateException("the client has no back channel");
						}
						XdrEncoder ops = new XdrEncoder(128);
						ops.writeInt(Nfs4.OP_CB_NOTIFY).writeInt(d.stateId().seqid).writeFixedOpaque(d.stateId().other).writeOpaque(fh);
						ops.writeInt(1).writeIntArray(new int[] {1 << type}).writeOpaque(values);
						XdrDecoder r = callBack(s, ops, 1);
						r.readInt();
						int status = r.readInt();
						if( status != Nfs4.NFS4_OK ) {
							throw new IllegalStateException("CB_NOTIFY answered "+status+" ("+Nfs4Errors.describe(status)+")");
						}
					} catch (Exception e) {
						server.logInfo("Client "+c+" could not be told of a change in "+dir+": "+e.getMessage()
							+"; its directory delegation is taken back");
						server.getStateManager().dropDirectory(d);
					}
				}
			});
		} catch (java.util.concurrent.RejectedExecutionException e) {
			// the server is stopping
		}
	}

	/** notify_remove4: the entry's name, no attributes, no cookie */
	private static void removeEntry(XdrEncoder e, String name) {
		e.writeString(name).writeInt(0).writeInt(0).writeLong(0);
	}

	/** notify_add4: the entry's name, no attributes, no cookie, no previous entry, and not the last */
	private static void addEntry(XdrEncoder e, String name) {
		e.writeString(name).writeInt(0).writeInt(0).writeInt(0).writeInt(0).writeBoolean(false);
	}

	/** Send the CB_RECALL of a delegation, once, in a thread of its own. */
	public void recall(DelegationState d, byte[] fh) {
		if( !d.recallSent.compareAndSet(false, true) ) {
			return;
		}
		if( d.getClient().isV41() ) {
			recallOverSession(d, fh);
			return;
		}
		executor.execute(() -> {
			ClientRecord c = d.getClient();
			XdrEncoder args = new XdrEncoder();
			args.writeString("").writeInt(0).writeUnsignedInt(c.cbIdent & 0xffffffffL).writeInt(1);
			args.writeInt(Nfs4.OP_CB_RECALL).writeInt(d.stateId().seqid).writeFixedOpaque(d.stateId().other);
			args.writeBoolean(false).writeOpaque(fh);
			try {
				XdrDecoder r = call(c, Nfs4.CB_COMPOUND, args);
				int status = r.readInt();
				if( status != Nfs4.NFS4_OK ) {
					server.logDebug(() -> "CB_RECALL to client "+c+" answered "+status);
				}
			} catch (Exception e) {
				c.cbUp = false;
				server.logInfo("Recalling a delegation from client "+c+" failed: "+e.getMessage()
					+"; it is revoked when the lease runs out");
			}
		});
	}

	private void recallOverSession(DelegationState d, byte[] fh) {
		executor.execute(() -> {
			ClientRecord c = d.getClient();
			Session s = c.backSession;
			try {
				if( s == null ) {
					throw new IllegalStateException("the client has no back channel");
				}
				XdrEncoder ops = new XdrEncoder(64);
				ops.writeInt(Nfs4.OP_CB_RECALL).writeInt(d.stateId().seqid).writeFixedOpaque(d.stateId().other);
				ops.writeBoolean(false).writeOpaque(fh);
				XdrDecoder r = callBack(s, ops, 1);
				r.readInt();
				int status = r.readInt();
				if( status != Nfs4.NFS4_OK ) {
					server.logDebug(() -> "CB_RECALL to client "+c+" answered "+status);
				}
			} catch (Exception e) {
				c.cbUp = false;
				server.logInfo("Recalling a delegation from client "+c+" over its back channel failed: "+e.getMessage()
					+"; it is revoked when the lease runs out");
			}
		});
	}

	/** @return the host and port of a universal address (RFC 7530 section 3.3.9) */
	static InetSocketAddress address(String netid, String addr) {
		if( !"tcp".equals(netid) && !"tcp6".equals(netid) ) {
			throw new IllegalArgumentException("netid "+netid+" isn't tcp or tcp6");
		}
		int p2 = addr.lastIndexOf('.');
		int p1 = p2 < 1 ? -1 : addr.lastIndexOf('.', p2-1);
		if( p1 < 1 ) {
			throw new IllegalArgumentException("address "+addr+" has no port");
		}
		int port = (Integer.parseInt(addr.substring(p1+1, p2)) << 8) | Integer.parseInt(addr.substring(p2+1));
		if( port < 1 || port > 65535 ) {
			throw new IllegalArgumentException("port "+port);
		}
		String host = addr.substring(0, p1);
		try {
			return new InetSocketAddress(InetAddress.getByName(host), port);
		} catch (java.net.UnknownHostException e) {
			throw new IllegalArgumentException("host "+host);
		}
	}

	/** @return the RPC reply's results, after its accept status */
	private XdrDecoder call(ClientRecord c, int proc, XdrEncoder args) throws Exception {
		InetSocketAddress to = address(c.cbNetid, c.cbAddr);
		InetAddress from = c.cbFrom;
		if( from == null || !from.equals(to.getAddress()) ) {
			throw new IllegalArgumentException("it isn't the host "+from+" that the client's SETCLIENTID came from");
		}
		int xid = xids.incrementAndGet();
		XdrEncoder e = new XdrEncoder(128);
		e.writeInt(0); // the record header, set below
		e.writeInt(xid).writeInt(Rpc.CALL).writeInt(Rpc.RPC_VERSION).writeUnsignedInt(c.cbProgram)
			.writeInt(Nfs4.NFS4_CALLBACK_VERSION).writeInt(proc);
		// AUTH_SYS, not AUTH_NONE: a Linux client refuses a callback but CB_NULL that has no credential (the call is denied)
		e.writeInt(Rpc.AUTH_SYS).writeOpaque(new AuthSys((int) System.currentTimeMillis(), "parley-nfs", 0, 0, new long[0]).encode());
		e.writeInt(Rpc.AUTH_NONE).writeOpaque(new byte[0]);
		e.write(args);
		Rpc.finishRecord(e);
		CompletableFuture<byte[]> reply = new CompletableFuture<byte[]>();
		HubProcessor processor = new HubProcessor() {
			@Override
			public void onConnect(HubConnection connection) {
				// before the call is written, so the reply is read by records
				connection.setDecoder(new FrameHubDecoder(new RecordMarkingDecoder(RECORD_LIMIT)));
				try {
					connection.write(e.array(), 0, e.size());
				} catch (IOException ex) {
					reply.completeExceptionally(ex);
				}
			}

			@Override
			public void onMessage(HubConnection connection, Object message) {
				if( message != FrameHubDecoder.NOTHING ) {
					ByteBuffer frame = (ByteBuffer) message;
					byte[] b = new byte[frame.remaining()];
					frame.get(b);
					reply.complete(b);
				}
			}

			@Override
			public void onError(HubConnection connection, Throwable error) {
				reply.completeExceptionally(error);
			}

			@Override
			public void onClose(HubConnection connection) {
				reply.completeExceptionally(new IOException("the client closed the connection without answering"));
			}
		};
		HubConnection connection = hub.connect(to.getAddress().getHostAddress(), to.getPort(), false, c2 -> processor, CALL_TIMEOUT);
		try {
			XdrDecoder in = new XdrDecoder(reply.get(CALL_TIMEOUT, TimeUnit.MILLISECONDS));
			if( in.readInt() != xid || in.readInt() != Rpc.REPLY ) {
				throw new IllegalStateException("not the reply to the call");
			}
			if( in.readInt() != Rpc.MSG_ACCEPTED ) {
				throw new IllegalStateException("the call was denied");
			}
			in.readInt();
			in.readOpaque(Rpc.MAX_AUTH_BYTES);
			int accept = in.readInt();
			if( accept != Rpc.SUCCESS ) {
				throw new IllegalStateException("accept status "+accept);
			}
			return in;
		} finally {
			connection.close();
		}
	}

	@Override
	public void close() {
		executor.shutdownNow();
		notifier.shutdownNow();
		hub.close();
	}
}
