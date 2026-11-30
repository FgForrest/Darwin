package one.edee.darwin.storage;

import lombok.NonNull;
import one.edee.darwin.model.Platform;
import one.edee.darwin.model.version.VersionDescriptor;
import org.springframework.lang.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * State of the Darwin tables for all components read at once: the stored versions and the names of finished patches.
 * Darwin uses it while the application starts to recognize an up-to-date component without asking the database for
 * each of them; whatever the snapshot does not confirm is checked in the database.
 * <p>
 * The snapshot is shared by all Darwin instances of the start, so it cannot be changed once it has been created.
 */
public final class StorageSnapshot {
	private final Platform platform;
	private final Map<String, String> versions;
	private final Map<String, Set<String>> finishedPatchNames;

	/**
	 * Creates the snapshot from copies of the passed data.
	 *
	 * @param platform           database platform the finished patches were read for
	 * @param versions           trimmed stored versions by component name; a component whose version is blank or
	 *                           recorded more than once must be left out, so that Darwin asks the database about it
	 * @param finishedPatchNames names of finished patches by component name
	 */
	public StorageSnapshot(
		@NonNull Platform platform,
		@NonNull Map<String, String> versions,
		@NonNull Map<String, Set<String>> finishedPatchNames
	) {
		this.platform = platform;
		this.versions = Collections.unmodifiableMap(new HashMap<>(versions));
		final Map<String, Set<String>> patchNames = new HashMap<>(finishedPatchNames.size() * 2);
		for (Map.Entry<String, Set<String>> entry : finishedPatchNames.entrySet()) {
			patchNames.put(entry.getKey(), Collections.unmodifiableSet(new HashSet<>(entry.getValue())));
		}
		this.finishedPatchNames = Collections.unmodifiableMap(patchNames);
	}

	/**
	 * Returns the database platform the finished patches were read for.
	 */
	@NonNull
	public Platform getPlatform() {
		return this.platform;
	}

	/**
	 * Returns the stored version of the component, or null when the snapshot holds none for it - which means that the
	 * database must be asked, not that the component has no version.
	 */
	@Nullable
	public VersionDescriptor getVersion(@NonNull String componentName) {
		final String version = this.versions.get(componentName);
		return version == null ? null : new VersionDescriptor(version);
	}

	/**
	 * Returns names of finished patches of the component, empty when none is recorded. The set cannot be modified.
	 */
	@NonNull
	public Set<String> getFinishedPatchNames(@NonNull String componentName) {
		final Set<String> patchNames = this.finishedPatchNames.get(componentName);
		return patchNames == null ? Collections.emptySet() : patchNames;
	}

}
