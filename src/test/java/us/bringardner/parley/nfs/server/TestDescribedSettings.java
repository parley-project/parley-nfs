package us.bringardner.parley.nfs.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import us.bringardner.parley.core.setting.SettingDescriptor;

/** Every setting of an NFS server has a descriptor. No server is started. */
public class TestDescribedSettings {

	@Test
	public void everySettingHasADescriptor() throws Exception {
		Set<String> described = new TreeSet<>();
		for (SettingDescriptor d : new NfsServer().getSettingDescriptors()) {
			described.add(d.getKey());
		}
		Set<String> missing = new TreeSet<>();
		for (Field f : NfsServer.class.getDeclaredFields()) {
			if (Modifier.isStatic(f.getModifiers()) && f.getName().startsWith("PROPERTY_")
					&& !f.getName().equals("PROPERTY_PREFIX")) {
				String name = (String) f.get(null);
				if (!described.contains(name)) {
					missing.add(name);
				}
			}
		}
		assertEquals(Set.of(), missing);
	}
}
