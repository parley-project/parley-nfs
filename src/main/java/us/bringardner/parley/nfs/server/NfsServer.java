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

import java.util.concurrent.ConcurrentHashMap;
import us.bringardner.parley.core.setting.SettingType;
import us.bringardner.parley.core.setting.SettingDescriptor;
import java.io.IOException;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import us.bringardner.parley.core.NamedExecutors;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.nfs.protocol.Nfs4;
import us.bringardner.parley.nfs.rpc.RecordMarkingDecoder;
import us.bringardner.parley.net.server.ParleyServer;
import us.bringardner.parley.net.server.ServerMain;

/**
 * An NFS version 4.0 server (RFC 7530) on parley-net's ParleyServer, sharing one
 * folder of any FileSource.
 * <p>
 * Settings, with the prefix {@value #PROPERTY_PREFIX}:
 * <ul>
 * <li>{@code port}: default {@value Nfs4#DEFAULT_PORT}</li>
 * <li>{@code export}: the folder to share, a path on the default FileSource factory or a
 * filesource: URL. It has no default: the installer must decide what is shared.</li>
 * <li>{@code exportName}: its name in logs and permission checks, default {@value #DEFAULT_EXPORT_NAME}</li>
 * <li>{@code readOnly}: true to refuse every change, default false</li>
 * <li>{@code exports}: instead of {@code export}, the names of several exports, comma separated; each
 * has {@code export.<name>} (the folder, as {@code export}) and optionally {@code export.<name>.readOnly}.
 * Clients then see a read-only folder of the exports (decisions D27 to D32)</li>
 * <li>{@code hideUnreadableExports}: true (the default) to list in that folder only the exports a client
 * may read, false to list them all</li>
 * <li>{@code domain}: the domain of owner names (user@domain), which must match the clients'
 * NFSv4 domain; default the DNS domain of this host's name, else {@value #DEFAULT_DOMAIN}</li>
 * <li>{@code leaseTime}: default 90s</li>
 * <li>{@code mirrorLocks}: true to hold the clients' byte-range locks as FileSource locks too, so another
 *     Parley program that locks the file sees them (and a lock it holds is refused to the clients), default false (D68)</li>
 * <li>{@code enforceModes}: true to check the mode bits (owner, group, other) of every file that has no
 *     access control list, by the caller's registry name, for read, write, list, create, delete and rename (D73); needs a user registry; default false</li>
 * <li>{@code delegations}: true to give clients read delegations (needs a callback address that works), default false; none are given while mirrorLocks is on</li>
 * <li>{@code ioSize}: the most bytes one READ returns or one WRITE takes, default 1 MiB</li>
 * <li>{@code workerThreads}: requests that run at once (file access blocks), default {@value #DEFAULT_WORKER_THREADS}</li>
 * <li>{@code idmap}: properties file mapping AUTH_SYS uids to user names ({@link IdMap})</li>
 * <li>{@code anonymous}: the user that unmapped uids and AUTH_NONE are; unset refuses them</li>
 * <li>{@code authCacheTime}: how long a permission answer is kept, default 60s</li>
 * <li>{@code fileIdleTime}: how long an unused file stays open, default 30s</li>
 * </ul>
 * With a user registry (the server's provider setting, or {@link #setUserRegistry}) every request
 * is checked ({@link Authorizer}); without one the export is open to every client that can
 * connect, as a classic NFS export to a trusted network is (decision D5).
 *
 * @author Tony Bringardner
 */
public class NfsServer extends ParleyServer {

	/** READ_PLUS sends a run of at least this many zero bytes as a hole, not as data. */
	public static final int READ_PLUS_MIN_HOLE = 4096;

	private volatile int maxMinorVersion = 2;

	public static final String PROPERTY_PREFIX = "parley.nfs";
	public static final String PROPERTY_EXPORT = "export";
	public static final String PROPERTY_EXPORT_NAME = "exportName";
	public static final String PROPERTY_EXPORTS = "exports";
	/** The names of the listed exports that are read only */
	public static final String PROPERTY_READ_ONLY_EXPORTS = "readOnlyExports";
	public static final String PROPERTY_HIDE_UNREADABLE = "hideUnreadableExports";
	public static final String PROPERTY_READ_ONLY = "readOnly";
	public static final String PROPERTY_DOMAIN = "domain";
	public static final String PROPERTY_LEASE_TIME = "leaseTime";
	public static final String PROPERTY_IO_SIZE = "ioSize";
	public static final String PROPERTY_WORKER_THREADS = "workerThreads";
	public static final String PROPERTY_IDMAP = "idmap";
	public static final String PROPERTY_ANONYMOUS = "anonymous";
	public static final String PROPERTY_AUTH_CACHE_TIME = "authCacheTime";
	public static final String PROPERTY_FILE_IDLE_TIME = "fileIdleTime";
	public static final String PROPERTY_REPLAY_CACHE_SIZE = "replayCacheSize";
	/** The security flavors taken, comma separated: sys, krb5, krb5i, krb5p (decision D34). */
	/** The folder that keeps each export's node file, so handles survive a restart (decision D41). */
	public static final String PROPERTY_STATE_DIR = "stateDir";
	/** the file in the state folder that keeps the delegations (D67) */
	static final String DELEGATION_FILE = "delegations.state";
	public static final String PROPERTY_DELEGATIONS = "delegations";
	public static final String PROPERTY_WRITE_DELEGATIONS = "writeDelegations";
	public static final String PROPERTY_MIRROR_LOCKS = "mirrorLocks";
	/** the highest NFSv4 minor version served: 1 (the default, NFSv4.1 and 4.0) or 0 (4.0 only) */
	public static final String PROPERTY_MINOR_VERSION = "minorVersion";
	public static final String PROPERTY_ENFORCE_MODES = "enforceModes";
	/** The most nodes kept in memory per export (decision D42). */
	public static final String PROPERTY_MAX_NODES = "maxNodes";
	public static final String PROPERTY_SEC = "sec";
	public static final String PROPERTY_KRB5_PRINCIPAL = "krb5.principal";
	public static final String PROPERTY_KRB5_KEYTAB = "krb5.keytab";
	public static final String SEC_SYS = "sys";
	public static final String SEC_KRB5 = "krb5";
	public static final String SEC_KRB5I = "krb5i";
	public static final String SEC_KRB5P = "krb5p";
	/** The most RPCSEC_GSS contexts kept; the one idle longest goes when there are more. */
	static final int MAX_GSS_CONTEXTS = 4096;
	/** Names the settings file ({@link ServerMain}); without it no file is read. */
	public static final String CONFIG_PROPERTY = PROPERTY_PREFIX+".configFile";

	public static final String DEFAULT_EXPORT_NAME = "export";
	public static final String DEFAULT_DOMAIN = "localdomain";
	/** RFC 7530 leaves it to the server; 90 seconds is common. */
	public static final long DEFAULT_LEASE_TIME = 90_000;
	public static final int DEFAULT_IO_SIZE = 1024*1024;
	public static final int DEFAULT_WORKER_THREADS = 16;
	public static final long DEFAULT_AUTH_CACHE_TIME = 60_000;
	public static final long DEFAULT_FILE_IDLE_TIME = 30_000;
	public static final int DEFAULT_REPLAY_CACHE_SIZE = 1024;
	/** Room for the RPC and COMPOUND headers around the largest WRITE. */
	static final int RECORD_OVERHEAD = 64*1024;
	private static final int MAX_EXCLUSIVE = 10_000;

	/** the one export of a server that has no folder of exports */
	private volatile Export export;
	/** the exports of a server that has a folder of exports (null when it has one export) */
	private volatile List<Export> exports;
	/** the folder of exports (null when the server has one export) */
	private volatile Export pseudo;
	private volatile boolean hideUnreadable = true;
	private volatile StateManager stateManager;
	private volatile Delegations delegations;
	private volatile boolean writeDelegations;
	private final OpenFiles openFiles = new OpenFiles();
	private volatile Attributes attributes;
	private volatile Authorizer authorizer;
	private volatile AclPolicy aclPolicy;
	private volatile ReplayCache replayCache;
	private volatile int ioSize = DEFAULT_IO_SIZE;
	private volatile boolean authNoneAllowed = true;
	private volatile GssServer gss;
	private volatile java.util.Set<String> secs = Collections.singleton(SEC_SYS);
	private final byte[] writeVerifier = new byte[Nfs4.NFS4_VERIFIER_SIZE];
	private final Map<String, byte[]> exclusive = new LinkedHashMap<String, byte[]>() {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
			return size() > MAX_EXCLUSIVE;
		}
	};
	// how many calls may run at once: file access blocks, and each call can hold a large record
	private volatile Semaphore workers = new Semaphore(DEFAULT_WORKER_THREADS, true);
	private volatile ScheduledExecutorService timer;
	private volatile Thread stopper;

	/**
	 * Run the server as a service or a standalone process ({@link ServerMain}).
	 */
	public static void main(String[] args) throws Exception {
		ServerMain.run("NfsServer", args,
				() -> java.util.Collections.singletonList(ServerMain.service(new NfsServer(), "NfsServer")));
	}

	/** A server with the {@value #PROPERTY_PREFIX} settings */
	public NfsServer() {
		this(PROPERTY_PREFIX, Nfs4.DEFAULT_PORT);
	}

	/**
	 * @param prefix the prefix of this server's settings
	 * @param defaultPort the port when {@code <prefix>.port} isn't set
	 */
	public NfsServer(String prefix, int defaultPort) {
		setPropertyPrefix(prefix);
		setName(prefix);
		setDefaultPort(defaultPort);
		setProcessorFactory(() -> new NfsProcessor(this));
		new SecureRandom().nextBytes(writeVerifier);
	}

	/** The settings this server was given with {@link #applySettings}, by full name */
	private final Map<String, String> applied = new ConcurrentHashMap<String, String>();

	/** A setting given with {@link #applySettings} wins over the other places a property comes from. */
	@Override
	public String getProperty(String name, String defaultValue) {
		// null while the base class is being made
		String v = applied == null ? null : applied.get(name);
		return v != null ? v : super.getProperty(name, defaultValue);
	}

	@Override
	public List<SettingDescriptor> getSettingDescriptors() {
		List<SettingDescriptor> ret = super.getSettingDescriptors();
		ret.add(text(PROPERTY_EXPORT, "Shared folder",
				"The folder to share: a path on this machine or a filesource: URL. It must already exist. Required unless several exports are listed.", null));
		ret.add(text(PROPERTY_EXPORT_NAME, "Export name", "The export's name in logs and permission checks.", DEFAULT_EXPORT_NAME));
		ret.add(setting(PROPERTY_READ_ONLY, SettingType.TRUE_FALSE, "Read only", "Refuse every change to the shared folder.", "false"));
		ret.add(text(PROPERTY_STATE_DIR, "State folder",
				"A folder that remembers file handles, so they survive a restart. Without it clients can see stale handles after one.", null));

		ret.add(advanced(PROPERTY_EXPORTS, SettingType.LIST, "Shared folder", "Shared folders",
				"Instead of one shared folder: several. Each is a folder, or name=folder. The name is otherwise the folder's last part.", null));
		ret.add(advanced(PROPERTY_READ_ONLY_EXPORTS, SettingType.LIST, "Shared folder", "Read only exports",
				"The names of the exports that refuse every change.", null));
		ret.add(advanced(PROPERTY_HIDE_UNREADABLE, SettingType.TRUE_FALSE, "Shared folder", "Hide exports that can't be read",
				"List only the exports the client may read.", "true"));

		ret.add(advanced(PROPERTY_ANONYMOUS, SettingType.TEXT, "Permissions", "Anonymous user",
				"The user that unmapped uids and calls without a credential stand for. Empty: they are refused.", null));
		ret.add(advanced(PROPERTY_IDMAP, SettingType.TEXT, "Permissions", "Id map file",
				"A properties file of uid.<number>=<user name>.", null));
		ret.add(advanced(PROPERTY_AUTH_CACHE_TIME, SettingType.TIME_SPAN, "Permissions", "Permission cache time",
				"How long a permission answer is kept.", "60s"));
		ret.add(advanced(PROPERTY_ENFORCE_MODES, SettingType.TRUE_FALSE, "Permissions", "Check file mode bits",
				"Check the mode bits of files without an access control list, by the caller's name.", "false"));
		ret.add(advanced(PROPERTY_SEC, SettingType.LIST, "Permissions", "Security flavors",
				"Any of sys, krb5, krb5i and krb5p.", SEC_SYS));
		ret.add(advanced(PROPERTY_KRB5_PRINCIPAL, SettingType.TEXT, "Permissions", "Kerberos principal",
				"nfs/<host>@<REALM>. Needed for krb5.", null));
		ret.add(advanced(PROPERTY_KRB5_KEYTAB, SettingType.TEXT, "Permissions", "Kerberos keytab",
				"The file with the server's keys. Needed for krb5.", null));

		ret.add(advanced(PROPERTY_DOMAIN, SettingType.TEXT, "Protocol", "NFSv4 domain",
				"The domain of owner names (user@domain); it must match the clients'. Empty: this host's.", null));
		ret.add(advanced(PROPERTY_MINOR_VERSION, SettingType.WHOLE_NUMBER, "Protocol", "Highest minor version",
				"2, 1 or 0: the highest NFSv4 minor version served.", "2"));
		ret.add(advanced(PROPERTY_LEASE_TIME, SettingType.TIME_SPAN, "Protocol", "Lease time", "At least 1s.", "90s"));
		ret.add(advanced(PROPERTY_DELEGATIONS, SettingType.TRUE_FALSE, "Protocol", "Read delegations",
				"Give clients read delegations.", "false"));
		ret.add(advanced(PROPERTY_WRITE_DELEGATIONS, SettingType.TRUE_FALSE, "Protocol", "Write delegations",
				"Give write delegations too. Needs read delegations.", "false"));
		ret.add(advanced(PROPERTY_MIRROR_LOCKS, SettingType.TRUE_FALSE, "Protocol", "Hold locks as file locks",
				"Hold the clients' byte-range locks as file locks too. No delegations are then given.", "false"));

		ret.add(advanced(PROPERTY_IO_SIZE, SettingType.WHOLE_NUMBER, "Performance", "Largest read or write",
				"Bytes, at least 4096.", String.valueOf(DEFAULT_IO_SIZE)));
		ret.add(advanced(PROPERTY_WORKER_THREADS, SettingType.WHOLE_NUMBER, "Performance", "Worker threads",
				"Threads that run requests.", String.valueOf(DEFAULT_WORKER_THREADS)));
		ret.add(advanced(PROPERTY_FILE_IDLE_TIME, SettingType.TIME_SPAN, "Performance", "Idle file time",
				"How long an unused file stays open.", "30s"));
		ret.add(advanced(PROPERTY_MAX_NODES, SettingType.WHOLE_NUMBER, "Performance", "Files kept in memory",
				"The most per export.", String.valueOf(NodeTable.DEFAULT_MAX_NODES)));
		ret.add(advanced(PROPERTY_REPLAY_CACHE_SIZE, SettingType.WHOLE_NUMBER, "Performance", "Replies kept",
				"Replies kept for a client that sends a call again; 0 for none.", String.valueOf(DEFAULT_REPLAY_CACHE_SIZE)));
		return ret;
	}

	private SettingDescriptor text(String key, String label, String description, String defaultValue) {
		return setting(key, SettingType.TEXT, label, description, defaultValue);
	}

	private SettingDescriptor setting(String key, SettingType type, String label, String description, String defaultValue) {
		return builder(key, type, "Shared folder", label, description, defaultValue).build();
	}

	private SettingDescriptor advanced(String key, SettingType type, String section, String label, String description,
			String defaultValue) {
		return builder(key, type, section, label, description, defaultValue).advanced(true).build();
	}

	private SettingDescriptor.Builder builder(String key, SettingType type, String section, String label, String description,
			String defaultValue) {
		String name = propertyName(key);
		SettingDescriptor.Builder b = SettingDescriptor.builder(key, type)
				.section(section)
				.label(label)
				.description(description)
				.setter(value -> applied.put(name, value.trim()))
				.getter(() -> getProperty(name, defaultValue == null ? "" : defaultValue));
		if( defaultValue != null ) {
			b.defaultValue(defaultValue);
		}
		return b;
	}

	/** NFS has no login: every call carries its credential. */
	@Override
	protected boolean isLoginRequired() {
		return false;
	}

	@Override
	protected String getSettingsFileProperty() {
		return CONFIG_PROPERTY;
	}

	/** The exports and the executors are made from the settings, so a server that has no usable ones doesn't start. */
	@Override
	protected void checkSettings(java.util.List<String> problems) {
		super.checkSettings(problems);
		try {
			prepare();
		} catch (IOException e) {
			problems.add(e.getMessage());
		}
	}

	private synchronized void prepare() throws IOException {
		shutdownTimer();
		if( export == null && exports == null ) {
			String names = getProperty(propertyName(PROPERTY_EXPORTS));
			if( names != null && !names.trim().isEmpty() ) {
				readExports(names);
			} else {
				String location = getProperty(propertyName(PROPERTY_EXPORT));
				if( location == null || location.trim().isEmpty() ) {
					throw new IOException(propertyName(PROPERTY_EXPORT)+" isn't set: it names the folder to share");
				}
				FileSource root = FileSourceFactory.getDefaultFactory().resolve(location.trim());
				String name = getProperty(propertyName(PROPERTY_EXPORT_NAME), DEFAULT_EXPORT_NAME).trim();
				Set<String> readOnlyNames = readOnlyNames();
				boolean readOnly = readOnlyNames.remove(name) || getBooleanProperty(propertyName(PROPERTY_READ_ONLY), false);
				checkAllFound(readOnlyNames);
				export = new Export(name, root, readOnly);
			}
		}
		if( exports != null ) {
			arrange(exports);
		}
		for (Export e : getExports()) {
			if( !e.getRoot().isDirectory() ) {
				throw new IOException("The export "+e+" doesn't exist or isn't a folder");
			}
		}
		hideUnreadable = getBooleanProperty(propertyName(PROPERTY_HIDE_UNREADABLE), true);
		long lease = getDuration(propertyName(PROPERTY_LEASE_TIME), DEFAULT_LEASE_TIME);
		if( lease < 1000 ) {
			throw new IOException(propertyName(PROPERTY_LEASE_TIME)+" must be at least 1s");
		}
		ioSize = getIntProperty(propertyName(PROPERTY_IO_SIZE), DEFAULT_IO_SIZE);
		if( ioSize < 4096 ) {
			throw new IOException(propertyName(PROPERTY_IO_SIZE)+" must be at least 4096");
		}
		String domain = getProperty(propertyName(PROPERTY_DOMAIN));
		if( domain == null || domain.trim().isEmpty() ) {
			domain = defaultDomain();
		}
		IdMap idMap = null;
		String idmap = getProperty(propertyName(PROPERTY_IDMAP));
		if( idmap != null && !idmap.trim().isEmpty() ) {
			idMap = IdMap.load(FileSourceFactory.getDefaultFactory().resolve(idmap.trim()));
		}
		long numberCache = getDuration(propertyName(PROPERTY_AUTH_CACHE_TIME), DEFAULT_AUTH_CACHE_TIME);
		IdNumbers numbers = new IdNumbers(getUserRegistry(), idMap, numberCache);
		attributes = new Attributes(domain.trim(), numbers, lease/1000, ioSize, ioSize);
		stateManager = new StateManager((int) (System.currentTimeMillis()/1000), lease);
		stateManager.setWarnings(message -> logWarn(message));
		stateManager.setPaths((export, fileid) -> {
			Export e = findExport(export);
			if( e == null ) {
				return null;
			}
			Node n = e.getNodes().find(fileid);
			return n != null ? n.getPath() : e.getNodes().storedPath(fileid);
		});
		maxMinorVersion = Math.max(0, Math.min(2, getIntProperty(propertyName(PROPERTY_MINOR_VERSION), 2)));
		if( getBooleanProperty(propertyName(PROPERTY_MIRROR_LOCKS), false) ) {
			stateManager.setLockMirror(new LockMirror(node -> node.getExport().resolve(node), message -> logWarn(message)));
			logInfo("Server "+getName()+": byte-range locks of clients are also held as file locks ("+propertyName(PROPERTY_MIRROR_LOCKS)+"=true)");
		}
		boolean wantDelegations = getBooleanProperty(propertyName(PROPERTY_DELEGATIONS), false);
		boolean wantWrites = getBooleanProperty(propertyName(PROPERTY_WRITE_DELEGATIONS), false);
		if( wantWrites && !wantDelegations ) {
			throw new IOException(propertyName(PROPERTY_WRITE_DELEGATIONS)+" needs "+propertyName(PROPERTY_DELEGATIONS)+"=true: write delegations are delegations that are also given for writing (decision D62)");
		}
		if( wantDelegations && stateManager.hasLockMirror() ) {
			// a client holding a delegation, read or write, takes its byte-range locks itself and never tells
			// the server, so they could not be held as file locks (decisions D69, D70)
			wantDelegations = false;
			wantWrites = false;
			logInfo("Server "+getName()+": no delegations are given, because "+propertyName(PROPERTY_MIRROR_LOCKS)+"=true: a client with a delegation keeps its locks to itself");
		}
		delegations = wantDelegations ? new Delegations(this) : null;
		writeDelegations = wantWrites;
		int replays = getIntProperty(propertyName(PROPERTY_REPLAY_CACHE_SIZE), DEFAULT_REPLAY_CACHE_SIZE);
		replayCache = replays > 0 ? new ReplayCache(replays) : null;
		String anonymous = getProperty(propertyName(PROPERTY_ANONYMOUS));
		if( anonymous != null && anonymous.trim().isEmpty() ) {
			anonymous = null;
		}
		authorizer = new Authorizer(getUserRegistry(), numbers, anonymous == null ? null : anonymous.trim(),
				getName(), getDuration(propertyName(PROPERTY_AUTH_CACHE_TIME), DEFAULT_AUTH_CACHE_TIME),
				message -> logInfo(message));
		aclPolicy = new AclPolicy(authorizer, attributes, getUserRegistry(),
				getDuration(propertyName(PROPERTY_AUTH_CACHE_TIME), DEFAULT_AUTH_CACHE_TIME));
		if( getBooleanProperty(propertyName(PROPERTY_ENFORCE_MODES), false) ) {
			aclPolicy.setEnforceModes(true);
			logInfo("Server "+getName()+": the mode bits of files are checked by the caller's name ("+propertyName(PROPERTY_ENFORCE_MODES)+"=true)");
		}
		authNoneAllowed = !authorizer.isChecking() || anonymous != null;
		prepareSecurity();
		if( !authorizer.isChecking() ) {
			logWarn("Server "+getName()+": no user registry, so every client that can connect may use "+describeExports());
		}

		workers = new Semaphore(Math.max(1, getIntProperty(propertyName(PROPERTY_WORKER_THREADS), DEFAULT_WORKER_THREADS)), true);
		long idle = getDuration(propertyName(PROPERTY_FILE_IDLE_TIME), DEFAULT_FILE_IDLE_TIME);
		prepareNodes();
		ScheduledExecutorService t = NamedExecutors.singleThreadScheduled(getName()+"-timer");
		long period = Math.max(500, Math.min(lease/4, 5000));
		t.scheduleWithFixedDelay(() -> housekeeping(idle), period, period, TimeUnit.MILLISECONDS);
		timer = t;
		for (Export e : getExports()) {
			t.execute(() -> {
				e.getNodes().pruneMissing();
				AclStore acls = e.getAcls();
				if( acls != null ) {
					int dropped = acls.pruneMissing(e);
					if( dropped > 0 ) {
						logInfo("Server "+getName()+": export "+e.getName()+" dropped "+dropped+" access control lists of files that are gone");
					}
				}
			});
		}
		logInfo("Server "+getName()+" shares "+describeExports()+", lease "+lease/1000+"s, domain "+domain
				+(authorizer.isChecking() ? ", users checked by the registry" : ""));
	}

	private final java.util.concurrent.atomic.AtomicBoolean aclsNeedStateDirSaid = new java.util.concurrent.atomic.AtomicBoolean();

	/** A client tried to set an access control list but there is no state folder: said once, because the client only sees "not supported". */
	void aclsNeedStateDir() {
		if( aclsNeedStateDirSaid.compareAndSet(false, true) ) {
			logInfo("Server "+getName()+": a client tried to set an access control list, which needs "+propertyName(PROPERTY_STATE_DIR)
				+" (it got NFS4ERR_ATTRNOTSUPP); this is said once");
		}
	}

	/** Open each export's node file (when there is a state folder) and set the node limit. */
	private void prepareNodes() throws IOException {
		int max = getIntProperty(propertyName(PROPERTY_MAX_NODES), NodeTable.DEFAULT_MAX_NODES);
		String dir = getProperty(propertyName(PROPERTY_STATE_DIR));
		FileSource state = null;
		if( dir != null && !dir.trim().isEmpty() ) {
			state = FileSourceFactory.getDefaultFactory().resolve(dir.trim());
			if( state.exists() && !state.isDirectory() ) {
				throw new IOException(propertyName(PROPERTY_STATE_DIR)+" "+dir+" is a file: it has to be a folder");
			}
			if( !state.exists() && !state.mkdirs() ) {
				throw new IOException("Can't make the folder "+propertyName(PROPERTY_STATE_DIR)+" "+dir+" (does its parent exist, and may the server write there?)");
			}
		}
		for (Export e : getExports()) {
			if( state == null ) {
				e.getNodes().close();
				e.getNodes().setMaxNodes(max);
				closeAcls(e);
			} else {
				e.getNodes().open(new NodeStore(state.getChild(e.stateFileName())), max);
				logInfo("Server "+getName()+": export "+e.getName()+" keeps "+e.getNodes().storedSize()+" file identities in "+state);
				AclStore acls = new AclStore(state.getChild(e.aclFileName()));
				acls.open();
				e.setAcls(acls);
				logInfo("Server "+getName()+": export "+e.getName()+" keeps "+acls.size()+" access control lists in "+state);
			}
		}
		if( state == null ) {
			// said at every start, since a server meant to keep running needs the folder (decision D41); a test or a
			// short job doesn't
			logWarn("Server "+getName()+": no "+propertyName(PROPERTY_STATE_DIR)+", so after a restart the handle of a file that was renamed, "
				+"or whose path is longer than 119 bytes, is stale; access control lists can't be set (NFS4ERR_ATTRNOTSUPP)"
				+(delegations != null ? "; delegations aren't kept" : "")
				+". That is fine for a test or a short job; set "+propertyName(PROPERTY_STATE_DIR)+" for a server that is to keep running");
		}
		if( state != null && delegations != null ) {
			// delegations are kept, so that their clients can reclaim them after a restart (D67)
			DelegationStore store = new DelegationStore(state.getChild(DELEGATION_FILE));
			int n = stateManager.recover(store, System.currentTimeMillis());
			logInfo("Server "+getName()+": delegations are kept in "+store+"; "+n+" of the run before can be reclaimed for "
				+stateManager.getLeaseMillis()/1000+"s"+(n > 0 ? ", the files wait until then" : ""));
		}
	}

	private static void closeAcls(Export e) {
		AclStore acls = e.getAcls();
		e.setAcls(null);
		if( acls != null ) {
			try {
				acls.close();
			} catch (IOException ex) {
				// closing; nothing more to do
			}
		}
	}

	private static String defaultDomain() {
		try {
			String host = InetAddress.getLocalHost().getCanonicalHostName();
			int dot = host.indexOf('.');
			if( dot > 0 && dot < host.length()-1 && !Character.isDigit(host.charAt(host.length()-1)) ) {
				return host.substring(dot+1);
			}
		} catch (IOException e) {
			// the default
		}
		return DEFAULT_DOMAIN;
	}

	private void housekeeping(long idle) {
		try {
			long now = System.currentTimeMillis();
			StateManager s = stateManager;
			if( s != null ) {
				s.revokeOverdue(now);
				s.endGrace(now);
				for (Node n : s.expire(now)) {
					if( !s.hasOpens(n) ) {
						openFiles.release(n);
					}
				}
			}
			// a stream opened for an OPEN for writing stays open while the file has one (D16)
			for (IOException e : openFiles.closeIdle(now, idle, n -> s != null && s.hasWriteOpen(n))) {
				logError("Closing an idle file failed", e);
			}
			for (Export e : getExports()) {
				e.getNodes().trim(false);
				e.getNodes().flush();
				if( e.getAcls() != null ) {
					e.getAcls().flush();
				}
			}
		} catch (IOException | RuntimeException e) {
			logError("NFS housekeeping failed", e);
		}
	}

	/**
	 * Stop accepting and close the connections (ParleyServer), then, once the server thread has
	 * closed them (after their last calls), close the files.
	 * Returns at once.
	 */
	@Override
	public void stop() {
		super.stop();
		Thread t = NamedExecutors.newThread(getName()+"-stop", () -> {
			long end = System.currentTimeMillis()+ServerMain.STOP_TIMEOUT;
			try {
				while( isRunning() && System.currentTimeMillis() < end ) {
					Thread.sleep(20);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			shutdownTimer();
			for (Export e : getExports()) {
				try {
					e.getNodes().close();
				} catch (IOException ex) {
					logError("Closing the node file of "+e.getName()+" failed", ex);
				}
				closeAcls(e);
			}
			Delegations d = delegations;
			if( d != null ) {
				d.close();
			}
			stateManager.closeLockMirror();
			try {
				stateManager.closeStore();
			} catch (IOException ex) {
				logError("Closing the delegation file failed", ex);
			}
			GssServer g = gss;
			gss = null;
			if( g != null ) {
				g.close();
			}
			List<IOException> errors = openFiles.closeAll();
			for (IOException e : errors) {
				logError("Closing a file failed", e);
			}
		});
		stopper = t;
		t.start();
	}

	/**
	 * Wait until a {@link #stop()} has finished: the calls finished and the files closed.
	 * @return false if it hadn't finished within the time
	 */
	public boolean awaitStopped(long millis) throws InterruptedException {
		Thread t = stopper;
		if( t != null ) {
			t.join(millis);
			return !t.isAlive();
		}
		return true;
	}

	private synchronized void shutdownTimer() {
		ScheduledExecutorService t = timer;
		if( t != null ) {
			t.shutdownNow();
			timer = null;
		}
	}

	// ------------------------------------------------------------ for the handler and Compound

	/** @return the largest record a connection takes */
	int getRecordLimit() {
		return ioSize+RECORD_OVERHEAD;
	}

	/** @return the permits of {@value #PROPERTY_WORKER_THREADS}: one for each call that is running */
	Semaphore getWorkers() {
		return workers;
	}

	/** @return the export of a server that has just one, else null */
	public Export getExport() {
		return export;
	}

	/** @param export the folder to share, instead of the one {@code <prefix>.export} names */
	public void setExport(Export export) {
		this.export = export;
		this.exports = null;
		this.pseudo = null;
	}

	/**
	 * Share several exports in a read-only folder of exports (decisions D27 to D32), instead of the
	 * ones {@code <prefix>.exports} names. Each export's name is its name in the folder.
	 */
	public void setExports(Collection<Export> exports) {
		this.export = null;
		this.pseudo = null;
		this.exports = new ArrayList<Export>(exports);
	}

	/** @return every export (the one export, or the ones in the folder of exports) */
	public List<Export> getExports() {
		List<Export> list = exports;
		if( list != null ) {
			return Collections.unmodifiableList(list);
		}
		return export == null ? Collections.<Export>emptyList() : Collections.singletonList(export);
	}

	/** @return what PUTROOTFH gives: the folder of exports, else the one export */
	public Export getRootExport() {
		Export p = pseudo;
		return p != null ? p : export;
	}

	/** @return the folder of exports, null when the server has one export */
	public Export getPseudoRoot() {
		return pseudo;
	}

	/** @return the export in the folder of exports with that name, or null */
	public Export findExport(String name) {
		for (Export e : getExports()) {
			if( e.getName().equals(name) ) {
				return e;
			}
		}
		return null;
	}

	/** @return the export (or the folder of exports) with that handle tag, or null */
	public Export findExport(int tag) {
		Export p = pseudo;
		if( p != null && p.getTag() == tag ) {
			return p;
		}
		for (Export e : getExports()) {
			if( e.isTagged() && e.getTag() == tag ) {
				return e;
			}
		}
		return null;
	}

	/**
	 * @return the node of a file handle, in the export its tag names
	 * @throws Nfs4Exception NFS4ERR_BADHANDLE if it isn't one of this server's handles, NFS4ERR_STALE
	 * for the handle of an export this server doesn't have
	 */
	public Node fromHandle(byte[] handle) throws Nfs4Exception {
		Integer tag = Export.handleTag(handle);
		Export e = tag == null ? export : findExport(tag);
		if( e == null ) {
			throw new Nfs4Exception(tag == null ? Nfs4.NFS4ERR_BADHANDLE : Nfs4.NFS4ERR_STALE, "no such export");
		}
		return e.fromHandle(handle);
	}

	/** @return true to list in the folder of exports only the exports a client may read */
	public boolean isHidingUnreadableExports() {
		return hideUnreadable;
	}

	private String describeExports() {
		Export one = export;
		if( one != null ) {
			return one.toString();
		}
		List<Export> list = getExports();
		StringBuilder b = new StringBuilder("exports");
		for (Export e : list) {
			b.append(b.length() == 7 ? " " : ", ").append(e);
		}
		return b.toString();
	}

	/**
	 * Make the exports from the {@code exports} setting: each entry is a folder, shared under the folder's
	 * last part, or {@code name=folder}.
	 */
	private void readExports(String names) throws IOException {
		String single = getProperty(propertyName(PROPERTY_EXPORT));
		if( single != null && !single.trim().isEmpty() ) {
			throw new IOException(propertyName(PROPERTY_EXPORT)+" and "+propertyName(PROPERTY_EXPORTS)
				+" are both set: use one folder, or a list of folders");
		}
		Set<String> readOnlyNames = readOnlyNames();
		Set<String> found = new HashSet<String>();
		boolean allReadOnly = getBooleanProperty(propertyName(PROPERTY_READ_ONLY), false);
		List<Export> list = new ArrayList<Export>();
		for (String n : names.split(",")) {
			String entry = n.trim();
			if( entry.isEmpty() ) {
				continue;
			}
			String name = null;
			String location = entry;
			// a filesource: URL can have '=' in its query, so only a plain word before '=' is a name
			int equals = entry.indexOf('=');
			if( equals >= 0 && isName(entry.substring(0, equals)) ) {
				name = entry.substring(0, equals).trim();
				location = entry.substring(equals+1).trim();
				if( name.isEmpty() || location.isEmpty() ) {
					throw new IOException(propertyName(PROPERTY_EXPORTS)+": '"+entry+"' isn't name=folder");
				}
			} else if( isName(entry) && getProperty(propertyName(PROPERTY_EXPORT+"."+entry)) != null ) {
				// the earlier form: a list of names. Don't take the name for a folder
				throw new IOException(propertyName(PROPERTY_EXPORT+"."+entry)+" is no longer used: put the folder in "
						+propertyName(PROPERTY_EXPORTS)+" as "+entry+"=<folder>");
			}
			FileSource root = FileSourceFactory.getDefaultFactory().resolve(location);
			if( name == null ) {
				name = root.getName();
				if( name == null || name.isEmpty() ) {
					throw new IOException(location+" has no folder name: give it one as name=folder");
				}
			}
			found.add(name);
			list.add(new Export(name, root, allReadOnly || readOnlyNames.contains(name)));
		}
		if( list.isEmpty() ) {
			throw new IOException(propertyName(PROPERTY_EXPORTS)+" names no export");
		}
		readOnlyNames.removeAll(found);
		checkAllFound(readOnlyNames);
		exports = list;
	}

	/** @return true if the text can be an export's name rather than a path or a URL */
	private static boolean isName(String text) {
		return text.indexOf('/') < 0 && text.indexOf('\\') < 0 && text.indexOf(':') < 0;
	}

	/** @return the names in the {@code readOnlyExports} setting */
	private Set<String> readOnlyNames() {
		Set<String> ret = new LinkedHashSet<String>();
		for (String n : getProperty(propertyName(PROPERTY_READ_ONLY_EXPORTS), "").split(",")) {
			if( !n.trim().isEmpty() ) {
				ret.add(n.trim());
			}
		}
		return ret;
	}

	/** A read only name that is no export would leave a folder writable: refuse it. */
	private void checkAllFound(Set<String> unknown) throws IOException {
		if( !unknown.isEmpty() ) {
			throw new IOException(propertyName(PROPERTY_READ_ONLY_EXPORTS)+" names no export: "+String.join(", ", unknown));
		}
	}

	/** Check the names, give each export its handle tag and make the folder of exports (once). */
	private void arrange(List<Export> list) throws IOException {
		if( pseudo != null ) {
			return;
		}
		java.util.Set<String> names = new HashSet<String>();
		java.util.Set<Integer> tags = new HashSet<Integer>();
		for (Export e : list) {
			try {
				Export.checkName(e.getName());
			} catch (Nfs4Exception ex) {
				throw new IOException("The export name '"+e.getName()+"' can't be a folder name: "+ex.getMessage());
			}
			if( !names.add(e.getName()) ) {
				throw new IOException("There are two exports named "+e.getName()+": name one with name=folder");
			}
			int tag = (int) (NodeTable.hash(e.getName()) & 0x7fffffff);
			if( tag == 0 || !tags.add(tag) ) {
				throw new IOException("The export "+e.getName()+" has the same handle tag as another: rename one");
			}
		}
		Export p = Export.pseudoRoot(names);
		if( tags.contains(p.getTag()) ) {
			throw new IOException("An export has the handle tag of the folder of exports: rename it");
		}
		for (Export e : list) {
			e.tagged((int) (NodeTable.hash(e.getName()) & 0x7fffffff));
		}
		pseudo = p;
	}

	/** @return true if a client that opens a file for writing may be given a write delegation (D62) */
	public boolean getWriteDelegations() {
		return writeDelegations;
	}

	/** @return the calls to clients, null unless {@code parley.nfs.delegations} is on (D47) */
	public Delegations getDelegations() {
		return delegations;
	}

	public StateManager getStateManager() {
		return stateManager;
	}

	public OpenFiles getOpenFiles() {
		return openFiles;
	}

	public Attributes getFileAttributes() {
		return attributes;
	}

	/** @return the duplicate request cache, or null when {@value #PROPERTY_REPLAY_CACHE_SIZE} is 0 */
	public ReplayCache getReplayCache() {
		return replayCache;
	}

	private final java.util.concurrent.atomic.AtomicBoolean ownerNoticeGiven = new java.util.concurrent.atomic.AtomicBoolean();

	/** Says once that a new file couldn't be given to the caller who made it (decision D73). */
	void ownerOnCreateRefused(String why) {
		if( ownerNoticeGiven.compareAndSet(false, true) ) {
			logInfo("Server "+getName()+": a new file keeps the owner the file system gave it, because it can't be set to the caller ("
					+why+"); the mode bits of it are then checked against that owner. Said once.");
		}
	}

	public AclPolicy getAclPolicy() {
		return aclPolicy;
	}

	public Authorizer getAuthorizer() {
		return authorizer;
	}

	/** @return the highest NFSv4 minor version this server answers: 0, 1 or 2 */
	public int getMaxMinorVersion() {
		return maxMinorVersion;
	}

	public int getMaxRead() {
		return ioSize;
	}

	/** Read the security flavors and, for Kerberos, log in as the server's principal (decisions D33 to D36). */
	private void prepareSecurity() throws IOException {
		GssServer old = gss;
		gss = null;
		if( old != null ) {
			old.close();
		}
		java.util.Set<String> set = new HashSet<String>();
		String list = getProperty(propertyName(PROPERTY_SEC), SEC_SYS);
		for (String s : list.split(",")) {
			s = s.trim().toLowerCase();
			if( s.isEmpty() ) {
				continue;
			}
			if( !s.equals(SEC_SYS) && !s.equals(SEC_KRB5) && !s.equals(SEC_KRB5I) && !s.equals(SEC_KRB5P) ) {
				throw new IOException(propertyName(PROPERTY_SEC)+" has "+s+": it is a list of sys, krb5, krb5i and krb5p");
			}
			set.add(s);
		}
		if( set.isEmpty() ) {
			throw new IOException(propertyName(PROPERTY_SEC)+" is empty: it is a list of sys, krb5, krb5i and krb5p");
		}
		if( set.contains(SEC_KRB5) || set.contains(SEC_KRB5I) || set.contains(SEC_KRB5P) ) {
			String principal = getProperty(propertyName(PROPERTY_KRB5_PRINCIPAL));
			String keytab = getProperty(propertyName(PROPERTY_KRB5_KEYTAB));
			if( principal == null || principal.trim().isEmpty() ) {
				throw new IOException(propertyName(PROPERTY_KRB5_PRINCIPAL)+" isn't set: it is the server's Kerberos principal, nfs/<host>@<REALM>");
			}
			if( keytab == null || keytab.trim().isEmpty() ) {
				throw new IOException(propertyName(PROPERTY_KRB5_KEYTAB)+" isn't set: it is the file with the server's keys");
			}
			gss = new GssServer(principal.trim(), keytab.trim(), MAX_GSS_CONTEXTS);
			logInfo("Server "+getName()+": Kerberos as "+principal.trim()+", realm "+gss.getRealm()+", flavors "+set);
		}
		secs = set;
	}

	/** @return true if the flavor (sys, krb5, krb5i or krb5p) is one the server takes */
	public boolean allowsSec(String flavor) {
		return secs.contains(flavor);
	}

	/** @return the Kerberos side, null when no krb5 flavor is taken */
	public GssServer getGss() {
		return gss;
	}

	/** @return true if AUTH_NONE calls are taken (no registry, or an anonymous user) */
	public boolean isAuthNoneAllowed() {
		return authNoneAllowed;
	}

	/**
	 * @return the verifier of unstable WRITEs: it changes when the server restarts, so clients
	 * know to send again what wasn't committed
	 */
	public byte[] getWriteVerifier() {
		return writeVerifier.clone();
	}

	/** @return true if path was made by an EXCLUSIVE4 OPEN with this verifier (a retransmission) */
	boolean isExclusiveCreate(String path, byte[] verifier) {
		synchronized (exclusive) {
			return Arrays.equals(exclusive.get(path), verifier);
		}
	}

	void setExclusiveCreate(String path, byte[] verifier) {
		synchronized (exclusive) {
			exclusive.put(path, verifier.clone());
		}
	}
}
