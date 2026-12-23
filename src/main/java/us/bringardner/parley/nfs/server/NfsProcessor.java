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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.Semaphore;

import us.bringardner.parley.core.hub.HubConnection;
import us.bringardner.parley.net.IConnection;
import us.bringardner.parley.net.nio.FrameHubDecoder;
import us.bringardner.parley.net.server.AbstractEventProcessor;
import us.bringardner.parley.net.server.CloseReason;
import us.bringardner.parley.net.server.HubNioConnection;
import us.bringardner.parley.nfs.rpc.RecordMarkingDecoder;
import us.bringardner.parley.nfs.rpc.Rpc;

/**
 * One connection of an {@link NfsServer}: passes each record to an {@link NfsHandler}. A connection's calls run one
 * at a time, and no more than {@value NfsServer#PROPERTY_WORKER_THREADS} calls run at once over all of them.
 *
 * @author Tony Bringardner
 */
class NfsProcessor extends AbstractEventProcessor {

	private final NfsServer server;
	private transient NfsHandler handler;
	private transient HubNioConnection nio;

	NfsProcessor(NfsServer server) {
		this.server = server;
	}

	@Override
	public void setConnection(IConnection connection) {
		super.setConnection(connection);
		HubConnection hub = getHubConnection();
		handler = new NfsHandler(server);
		nio = new HubNioConnection(hub, this, handler);
		nio.setDecoder(new RecordMarkingDecoder(server.getRecordLimit()));
	}

	@Override
	public void onMessage(HubConnection connection, Object message) {
		if( message == FrameHubDecoder.NOTHING ) {
			return;
		}
		ByteBuffer frame = (ByteBuffer) message;
		nio.received(frame.remaining());
		// the reply to a callback doesn't wait its turn: a call that holds one may be waiting for it
		Semaphore workers = isReply(frame) ? null : server.getWorkers();
		if( workers != null ) {
			workers.acquireUninterruptibly();
		}
		try {
			handler.onMessage(nio, frame);
		} catch (Exception e) {
			handler.onError(nio, e);
			nio.close();
		} finally {
			if( workers != null ) {
				workers.release();
			}
		}
	}

	private static boolean isReply(ByteBuffer frame) {
		return frame.remaining() >= 8 && frame.getInt(frame.position()+4) == Rpc.REPLY;
	}

	@Override
	public void onError(HubConnection connection, Throwable error) {
		handler.onError(nio, error instanceof UncheckedIOException ? error.getCause() : error);
	}

	/** RPC has nothing to say before a connection closes */
	@Override
	public void replyClosing(CloseReason reason) throws IOException {
	}
}
