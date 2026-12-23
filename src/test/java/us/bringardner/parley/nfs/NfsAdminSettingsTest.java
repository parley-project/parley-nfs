package us.bringardner.parley.nfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.core.setting.SettingDescriptor;
import us.bringardner.parley.nfs.server.Export;
import us.bringardner.parley.nfs.server.NfsServer;

/** NfsServer configured from settings, as parley-server-admin does it. */
public class NfsAdminSettingsTest {

	@TempDir
	File dir;

	private NfsServer server;

	@AfterEach
	public void stop() throws Exception {
		if( server != null ) {
			server.stop(5000, false);
		}
	}

	@Test
	public void startsFromAppliedSettings() throws Exception {
		File shared = new File(dir, "shared");
		File state = new File(dir, "state");
		assertTrue(shared.mkdirs() && state.mkdirs());
		server = new NfsServer();
		Map<String, String> values = new LinkedHashMap<String, String>();
		values.put("parley.nfs.port", "0");
		values.put("parley.nfs.export", shared.getAbsolutePath());
		values.put("parley.nfs.exportName", "stuff");
		values.put("parley.nfs.readOnly", "true");
		values.put("parley.nfs.stateDir", state.getAbsolutePath());
		server.applySettings(values);
		server.startAndWait(10000);

		assertEquals(1, server.getExports().size());
		Export export = server.getExports().get(0);
		assertEquals("stuff", export.getName());
		assertTrue(export.isReadOnly());
		assertEquals(shared.getCanonicalPath(), new File(export.getRoot().getAbsolutePath()).getCanonicalPath());
	}

	@Test
	public void theSettingsAreDescribed() throws Exception {
		server = new NfsServer();
		Map<String, String> found = new LinkedHashMap<String, String>();
		for (SettingDescriptor d : server.getSettingDescriptors()) {
			found.put(d.getKey(), d.getLabel());
		}
		for (String key : new String[] {"export", "exportName", "readOnly", "stateDir"}) {
			assertTrue(found.containsKey(key), key);
		}
	}
}
