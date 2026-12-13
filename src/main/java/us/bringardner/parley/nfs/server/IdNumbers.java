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

import java.util.Set;
import java.util.concurrent.TimeUnit;

import us.bringardner.parley.core.cache.ExpiringCache;
import us.bringardner.parley.iam.ParleyPrincipal;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.iam.UserRegistryUnavailableException;

/**
 * The numbers NFS shows for users and groups, and the users behind the numbers it receives (decision D48).
 * <p>
 * A principal in the user registry carries them as attributes: {@value #UID} on a user and {@value #GID} on a
 * group. An AUTH_SYS uid is the user whose {@value #UID} attribute has that value (the registry's
 * {@code findByAttribute}); a file owner is sent as its user's {@value #UID}, a file group as its group's
 * {@value #GID}. The id map ({@link IdMap}) is the fallback for a user the registry doesn't give a number.
 * Where two users have the same uid the registry gives no answer, since the call can't tell who it is, and the
 * id map decides. Answers are kept for a short time.
 *
 * @author Tony Bringardner
 */
public class IdNumbers {

	public static final String UID = "uid";
	public static final String GID = "gid";

	/** At most this many answers are kept; past it the one used least recently is dropped. */
	private static final int MAX_CACHED = 10_000;

	private final UserRegistry registry;
	private final IdMap idMap;
	private final long cacheNanos;
	/** Long for a uid or gid, String for a user name; a null value is kept too: there is none. */
	private final ExpiringCache<String, Object> cache = new ExpiringCache<>(MAX_CACHED);

	/**
	 * @param registry the user registry, null for none
	 * @param idMap the fallback, null for none
	 * @param cacheMillis how long an answer is kept
	 */
	public IdNumbers(UserRegistry registry, IdMap idMap, long cacheMillis) {
		this.registry = registry;
		this.idMap = idMap;
		this.cacheNanos = TimeUnit.MILLISECONDS.toNanos(cacheMillis);
	}

	/** @return true if there is a registry or an id map, so some number may be known */
	public boolean isEmpty() {
		return registry == null && (idMap == null || idMap.size() == 0);
	}

	/** @return the uid of a user: its {@value #UID} attribute, else the id map's, null for none */
	public Long uid(String userName) {
		return (Long) kept("u|"+userName, k -> {
			Long fromRegistry = number(userName, UID, false);
			if( fromRegistry != null ) {
				return fromRegistry;
			}
			return idMap == null ? null : idMap.uid(userName);
		});
	}

	/** @return the gid of a group: its {@value #GID} attribute, null for none */
	public Long gid(String groupName) {
		return (Long) kept("g|"+groupName, k -> number(groupName, GID, true));
	}

	/**
	 * @return the name of the user with this uid: the one user whose {@value #UID} attribute it is, else the id
	 * map's, null for none
	 * @throws UserRegistryUnavailableException if the registry can't answer now (nothing is kept)
	 */
	public String user(long uid) throws UserRegistryUnavailableException {
		return (String) keptOrFail("n|"+uid, k -> {
			String ret = null;
			if( registry != null ) {
				ParleyPrincipal found = null;
				int count = 0;
				Set<ParleyPrincipal> all = registry.findByAttribute(UID, Long.toString(uid));
				for (ParleyPrincipal p : all) {
					if( p.getKind() == UserRegistry.Kind.USER ) {
						found = p;
						count++;
					}
				}
				if( count == 1 ) {
					ret = found.getName();
				}
			}
			if( ret == null && idMap != null ) {
				ret = idMap.userName(uid);
			}
			return ret;
		});
	}

	private Object kept(String key, ExpiringCache.Loader<String, Object, RuntimeException> load) {
		return cache.get(key, cacheNanos, cacheNanos, load);
	}

	private Object keptOrFail(String key, ExpiringCache.Loader<String, Object, UserRegistryUnavailableException> load)
			throws UserRegistryUnavailableException {
		return cache.get(key, cacheNanos, cacheNanos, load);
	}

	/** The attribute of a principal as a number, null when it has none (or the registry can't say now). */
	private Long number(String name, String attribute, boolean group) {
		if( registry == null || name == null ) {
			return null;
		}
		try {
			ParleyPrincipal p = registry.findPrincipal(name);
			if( p == null || p.getKind() != (group ? UserRegistry.Kind.GROUP : UserRegistry.Kind.USER) ) {
				return null;
			}
			Object v = p.getAttribute(attribute);
			if( v == null ) {
				return null;
			}
			if( v instanceof Number ) {
				return ((Number) v).longValue();
			}
			return Long.parseLong(v.toString().trim());
		} catch (UserRegistryUnavailableException | NumberFormatException e) {
			return null;
		}
	}

	/** Forget the answers kept (the registry or id map changed). */
	public void clear() {
		cache.clear();
	}
}
