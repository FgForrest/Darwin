package one.edee.darwin.storage;

import one.edee.darwin.model.Platform;
import one.edee.darwin.model.version.VersionComparator;
import one.edee.darwin.model.version.VersionDescriptor;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The snapshot is shared by all Darwin instances of the start, so nobody may change it after it has been read.
 */
public class StorageSnapshotTest {

	@Test
	public void shouldNotChangeWithItsSources() {
		final Map<String, String> versions = new HashMap<>();
		versions.put("component", "1.1");
		final Set<String> patchNames = new HashSet<>();
		patchNames.add("create.sql");
		final Map<String, Set<String>> finishedPatchNames = new HashMap<>();
		finishedPatchNames.put("component", patchNames);

		final StorageSnapshot snapshot = new StorageSnapshot(Platform.H2, versions, finishedPatchNames);
		versions.put("component", "9.9");
		patchNames.add("patch_1.2.sql");

		assertEquals(0, new VersionComparator().compare(new VersionDescriptor("1.1"), snapshot.getVersion("component")));
		assertFalse(snapshot.getFinishedPatchNames("component").contains("patch_1.2.sql"));
	}

	@Test
	public void shouldNotChangeWithReturnedVersion() {
		final Map<String, String> versions = new HashMap<>();
		versions.put("component", "1.1");
		final StorageSnapshot snapshot = new StorageSnapshot(Platform.H2, versions, new HashMap<>());

		snapshot.getVersion("component").addNumericVersion(9);

		assertEquals(0, new VersionComparator().compare(new VersionDescriptor("1.1"), snapshot.getVersion("component")));
	}

	@Test
	public void shouldRejectChangeOfFinishedPatches() {
		final Map<String, Set<String>> finishedPatchNames = new HashMap<>();
		finishedPatchNames.put("component", new HashSet<>());
		final StorageSnapshot snapshot = new StorageSnapshot(Platform.H2, new HashMap<>(), finishedPatchNames);

		assertThrows(UnsupportedOperationException.class, () -> snapshot.getFinishedPatchNames("component").add("patch_1.2.sql"));
	}

	@Test
	public void shouldReturnNothingForUnknownComponent() {
		final StorageSnapshot snapshot = new StorageSnapshot(Platform.H2, new HashMap<>(), new HashMap<>());

		assertNull(snapshot.getVersion("unknown"));
		assertTrue(snapshot.getFinishedPatchNames("unknown").isEmpty());
	}

}
