package one.edee.darwin.utils;

import lombok.NonNull;
import lombok.extern.apachecommons.CommonsLog;
import one.edee.darwin.model.Platform;
import one.edee.darwin.storage.StorageSnapshot;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.lang.Nullable;

import javax.sql.DataSource;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Keeps what Darwin reads over and over while an application made of many Spring contexts starts - each of them may
 * run its own Darwin: the state of the Darwin tables of all components and the lists of patch resources found on the
 * classpath. Nothing of it changes during the start, so it is read once and shared.
 * <p>
 * The start lasts while the topmost (root) Spring application context of the caller is active and its configuration
 * is not frozen yet. The standard refresh freezes the configuration before it creates the regular singletons, so in
 * a plain Spring application the cache serves at most the beans created earlier in the refresh (e.g. dependencies
 * of post-processors) and is released when the refresh completes (after a failed refresh on its next use or
 * expiry); an application that keeps the configuration of its
 * root context open until all its child contexts have started (and freezes it then) gets the cache for that time.
 * The cache is released on the first event of the root context after its configuration has been frozen, when the root
 * context closes, when another root context starts, and when it has not been used for {@link #EXPIRATION_MINUTES}
 * minutes - there is no timer, the expiration is found on the next use of the cache. Outside the start everything
 * passes through.
 * <p>
 * The cache relies on what holds for the start of such an application: a data source leads to the same database for
 * the whole start, a classpath location is resolved through the class loader alone, and the Darwin tables only gain
 * records - a stored version or a finished patch is not taken back while the application starts. Darwin uses the
 * state read at start only to confirm that a component is up to date, so a state that misses something another node
 * has added since is harmless; whatever takes records back must call {@link #clear()}.
 * <p>
 * This class is internal to Darwin. Only {@link #clear()} is meant for others - tests that delete records of the Darwin
 * tables while the start of their root context lasts must call it.
 */
@CommonsLog
public final class StartupCache {
	/**
	 * The cache is released when it has not been used for this number of minutes.
	 */
	public static final int EXPIRATION_MINUTES = 5;
	private static final long EXPIRATION_NANOS = TimeUnit.MINUTES.toNanos(EXPIRATION_MINUTES);
	/**
	 * Marks a snapshot that could not be read (e.g. the infrastructure tables do not exist yet), so that the following
	 * Darwin instances do not try again until the snapshots are invalidated or the cache is released.
	 */
	private static final StorageSnapshot UNAVAILABLE = new StorageSnapshot(Platform.H2, Collections.emptyMap(), Collections.emptyMap());
	private static final AtomicReference<Entry> CURRENT = new AtomicReference<>();
	/**
	 * Root contexts that already have the release listener - Spring cannot remove a listener from a context.
	 */
	private static final Map<ApplicationContext, Boolean> LISTENED_ROOTS = Collections.synchronizedMap(new WeakHashMap<>());
	private static volatile LongSupplier clock = System::nanoTime;

	private StartupCache() {
	}

	/**
	 * Releases everything the cache keeps. Tests that delete records of the Darwin tables while the start of their
	 * root context lasts must call it, otherwise Darwin would consider the deleted components up to date.
	 */
	public static void clear() {
		final Entry entry = CURRENT.getAndSet(null);
		if (entry != null && log.isDebugEnabled()) {
			log.debug("Darwin startup cache cleared: " + entry.statistics());
		}
	}

	/**
	 * Returns the state of the Darwin tables read once while the application starts.
	 *
	 * @param resourceLoader context of the caller, the start is recognized from its root
	 * @param dataSource     database the storage reads
	 * @param storageType    type of the storage - another implementation may read other tables
	 * @param platform       database platform the state is read for
	 * @param loader         reads the state, returns null when it cannot be read
	 * @return the state, or null outside the start, when the state cannot be read, or when
	 * {@link #invalidateSnapshots()} was called or the cache was released while it was being read
	 */
	@Nullable
	public static StorageSnapshot getSnapshot(
		@Nullable ResourceLoader resourceLoader,
		@NonNull DataSource dataSource,
		@NonNull Class<?> storageType,
		@NonNull Platform platform,
		@NonNull Supplier<StorageSnapshot> loader
	) {
		final Entry entry = entry(resourceLoader);
		if (entry == null) {
			// outside the start nothing is shared - the caller reads the database itself
			return null;
		}
		final SnapshotKey key = new SnapshotKey(dataSource, storageType, platform);
		final Map<SnapshotKey, StorageSnapshot> snapshots = entry.snapshots.get();
		StorageSnapshot snapshot = snapshots.get(key);
		if (snapshot == null) {
			final StorageSnapshot loaded = loader.get();
			snapshot = loaded == null ? UNAVAILABLE : loaded;
			entry.snapshotLoads.incrementAndGet();
			snapshots.putIfAbsent(key, snapshot);
		} else {
			entry.snapshotReuses.incrementAndGet();
		}
		// checked after the store and after the lookup: a state that went to the map, or was found in it, after the
		// map had been replaced is never used
		if (entry.snapshots.get() != snapshots || CURRENT.get() != entry) {
			// an update under the lock has changed the database, or the cache has been released, while the state was
			// being read or looked up - the state may already be out of date, so nobody uses it
			return null;
		}
		return snapshot == UNAVAILABLE ? null : snapshot;
	}

	/**
	 * Forgets the state of the Darwin tables read at start, because an update has just changed the database. The next
	 * Darwin instance reads it again.
	 */
	public static void invalidateSnapshots() {
		final Entry entry = CURRENT.get();
		if (entry != null) {
			entry.snapshots.set(new ConcurrentHashMap<>());
		}
	}

	/**
	 * Returns the result of a classpath scan done once while the application starts. The caller always gets its own
	 * copy of the array, the resources in it are shared.
	 *
	 * @param resourceLoader loader the scan goes through, the start is recognized from the root of its context
	 * @param scannerType    type of the scanning object - a subclass may scan differently
	 * @param location       scanned classpath location including everything that affects the result
	 * @param scanner        performs the scan, never returns null
	 * @return resources found by the scan
	 */
	@NonNull
	public static Resource[] getResources(
		@Nullable ResourceLoader resourceLoader,
		@NonNull Class<?> scannerType,
		@NonNull String location,
		@NonNull Supplier<Resource[]> scanner
	) {
		final Entry entry = entry(resourceLoader);
		if (entry == null) {
			return scanner.get();
		}
		final ResourceKey key = new ResourceKey(Objects.requireNonNull(resourceLoader.getClassLoader()), scannerType, location);
		Resource[] resources = entry.scans.get(key);
		if (resources == null) {
			resources = scanner.get();
			entry.scans.putIfAbsent(key, resources);
			entry.scanReads.incrementAndGet();
		} else {
			entry.scanReuses.incrementAndGet();
		}
		return resources.clone();
	}

	/**
	 * Replaces the source of time, for tests.
	 */
	static void setClock(@NonNull LongSupplier newClock) {
		clock = newClock;
	}

	/**
	 * Returns true while the cache holds an entry of a root context, even an empty one, for tests.
	 */
	static boolean isActive() {
		return CURRENT.get() != null;
	}

	/**
	 * Returns the cache of the start the resource loader belongs to, or null when the loader is not an application
	 * context with a class loader or its root context does not start.
	 */
	@Nullable
	private static Entry entry(@Nullable ResourceLoader resourceLoader) {
		if (!(resourceLoader instanceof ApplicationContext) || resourceLoader.getClassLoader() == null) {
			return null;
		}
		final ApplicationContext root = getRoot((ApplicationContext) resourceLoader);
		final boolean starting = isStarting(root);
		final long now = clock.getAsLong();
		while (true) {
			final Entry current = CURRENT.get();
			if (current != null) {
				if (current.isExpired(now)) {
					release(current, "not used for " + EXPIRATION_MINUTES + " minutes");
					continue;
				}
				final ConfigurableApplicationContext currentRoot = current.root.get();
				if (currentRoot == null || !isStarting(currentRoot)) {
					release(current, "the start has finished");
					continue;
				}
				if (currentRoot == root) {
					current.lastUsed = now;
					return current;
				}
				if (!starting) {
					// a context outside the start must not release the cache of a starting root
					return null;
				}
			} else if (!starting) {
				return null;
			}
			final Entry created = new Entry((ConfigurableApplicationContext) root, now);
			if (CURRENT.compareAndSet(current, created)) {
				if (current != null) {
					logRelease(current, "another application context has started");
				}
				registerReleaseListener((ConfigurableApplicationContext) root);
				if (!isStarting(root)) {
					// the start finished (and its event passed) while the entry was being created
					release(created, "the start has finished");
					return null;
				}
				return created;
			}
		}
	}

	/**
	 * Returns the topmost ancestor of the context.
	 */
	@NonNull
	private static ApplicationContext getRoot(@NonNull ApplicationContext context) {
		ApplicationContext root = context;
		while (root.getParent() != null) {
			root = root.getParent();
		}
		return root;
	}

	/**
	 * Returns true while the context is active and its configuration is not frozen yet.
	 */
	private static boolean isStarting(@NonNull ApplicationContext context) {
		if (!(context instanceof ConfigurableApplicationContext)) {
			return false;
		}
		final ConfigurableApplicationContext configurableContext = (ConfigurableApplicationContext) context;
		try {
			return configurableContext.isActive() && !configurableContext.getBeanFactory().isConfigurationFrozen();
		} catch (IllegalStateException ignored) {
			// the bean factory of a closed context is not accessible any more
			return false;
		}
	}

	/**
	 * Registers the listener that releases the cache as soon as the root context finishes its start or closes.
	 */
	private static void registerReleaseListener(@NonNull ConfigurableApplicationContext root) {
		if (LISTENED_ROOTS.put(root, Boolean.TRUE) == null) {
			root.addApplicationListener(new ReleaseListener(root));
		}
	}

	/**
	 * Releases the cache unless it has been replaced in the meantime.
	 */
	private static void release(@NonNull Entry entry, @NonNull String reason) {
		if (CURRENT.compareAndSet(entry, null)) {
			logRelease(entry, reason);
		}
	}

	private static void logRelease(@NonNull Entry entry, @NonNull String reason) {
		if (log.isInfoEnabled()) {
			log.info("Darwin startup cache released (" + reason + "): " + entry.statistics());
		}
	}

	/**
	 * Releases the cache of its root context on the first event of the root context after the start has finished (an
	 * application finishing its start typically publishes an event right after it freezes the configuration) or when
	 * the root context closes. The root context receives the events of all its descendants, so the check must be cheap.
	 */
	private static final class ReleaseListener implements ApplicationListener<ApplicationEvent> {
		private final ConfigurableApplicationContext root;

		private ReleaseListener(@NonNull ConfigurableApplicationContext root) {
			this.root = root;
		}

		@Override
		public void onApplicationEvent(@NonNull ApplicationEvent event) {
			final Entry current = CURRENT.get();
			if (current == null || current.root.get() != this.root) {
				return;
			}
			if (event instanceof ContextClosedEvent && ((ContextClosedEvent) event).getApplicationContext() == this.root) {
				release(current, "the application context has been closed");
			} else if (!isStarting(this.root)) {
				release(current, "the start has finished");
			}
		}
	}

	/**
	 * Everything kept for one start of one root context. At most one entry exists at a time ({@link #CURRENT}), and
	 * it never refers to an application context strongly - the cache must not keep a finished, closed or abandoned
	 * context hierarchy with all its beans in memory. Strongly it holds only the data read at start and the class
	 * loaders it was read through; the data sources are held weakly.
	 */
	private static final class Entry {
		/**
		 * The root context whose start this entry serves. Held weakly so that the static cache never keeps the root
		 * context - and with it all its child contexts and their beans - alive. A cleared reference means the start is
		 * over and the entry is released on its next use.
		 */
		private final WeakReference<ConfigurableApplicationContext> root;
		/**
		 * The state of the Darwin tables (versions and finished patches of all components) per data source, storage
		 * type and platform. The first Darwin instance reads it, the following ones only look up their components in it
		 * instead of asking the database. Holds {@link #UNAVAILABLE} when the state could not be read, so that the
		 * following instances do not try again.
		 * <p>
		 * {@link #invalidateSnapshots()} replaces the map with an empty one after every update under the cluster lock,
		 * because the update has changed the database - a replacement instead of a lock. A state whose read overlapped
		 * the replacement ends up in the replaced map and is not used - it may already be out of date: a lookup checks,
		 * after it has stored or found a state, that the map it used is still the current one. A state read while an
		 * update is still running is stored until that update invalidates it; it may miss records the update adds, and
		 * whatever it misses is checked in the database.
		 */
		private final AtomicReference<Map<SnapshotKey, StorageSnapshot>> snapshots = new AtomicReference<>(new ConcurrentHashMap<>());
		/**
		 * Results of the classpath scans for patch resources per class loader, scanner type and location. Darwin scans
		 * the patch location of its component several times while it checks and updates it, and the update of Darwin
		 * itself scans the same location in every application context. A classpath location is resolved through the
		 * class loader, so the resources (classpath, URL or file resources) refer to it, not to an application context.
		 * Callers get their own copy of the array, so that one caller sorting or changing it does not affect the others.
		 */
		private final Map<ResourceKey, Resource[]> scans = new ConcurrentHashMap<>();
		/**
		 * How many times the state of the Darwin tables was read from the database. With {@link #snapshotReuses} it
		 * shows in the release log line how many database reads the cache has saved; it does not affect behaviour.
		 */
		private final AtomicInteger snapshotLoads = new AtomicInteger();
		/**
		 * How many times a Darwin instance used the state read before instead of asking the database; statistics for
		 * the release log line only.
		 */
		private final AtomicInteger snapshotReuses = new AtomicInteger();
		/**
		 * How many classpath scans were done; statistics for the release log line only.
		 */
		private final AtomicInteger scanReads = new AtomicInteger();
		/**
		 * How many times a classpath scan was served from the cache; statistics for the release log line only.
		 */
		private final AtomicInteger scanReuses = new AtomicInteger();
		/**
		 * Time of the last use ({@link #clock}, nanoseconds). The entry expires {@link #EXPIRATION_MINUTES} minutes
		 * after it - a safety net for a root context that neither finishes its start nor closes (a failed start, test
		 * support). There is no timer: the expiration is checked on the next use of the cache. Volatile, because
		 * every thread using the cache updates it without a lock.
		 */
		private volatile long lastUsed;

		private Entry(@NonNull ConfigurableApplicationContext root, long now) {
			this.root = new WeakReference<>(root);
			this.lastUsed = now;
		}

		private boolean isExpired(long now) {
			return now - this.lastUsed >= EXPIRATION_NANOS;
		}

		@NonNull
		private String statistics() {
			return "database state read " + this.snapshotLoads.get() + "x and reused " + this.snapshotReuses.get() +
				"x, classpath scans done " + this.scanReads.get() + "x and reused " + this.scanReuses.get() + "x";
		}
	}

	/**
	 * Identifies the state of the Darwin tables: the data source by identity, the storage type and the platform.
	 */
	private static final class SnapshotKey {
		/**
		 * Held weakly, so that an entry left over after its start does not keep the data source - and whatever it
		 * refers to, e.g. the beans of its application context - in memory. A key whose data source has been collected
		 * equals no other key, its state is never found again and goes away with the entry.
		 */
		private final WeakReference<DataSource> dataSource;
		/**
		 * Hash of the whole key, computed from the identity of the data source while it is reachable - the hash of
		 * a key must not change once its data source is collected.
		 */
		private final int hash;
		private final Class<?> storageType;
		private final Platform platform;

		private SnapshotKey(@NonNull DataSource dataSource, @NonNull Class<?> storageType, @NonNull Platform platform) {
			this.dataSource = new WeakReference<>(dataSource);
			this.hash = 31 * (31 * System.identityHashCode(dataSource) + storageType.hashCode()) + platform.hashCode();
			this.storageType = storageType;
			this.platform = platform;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof SnapshotKey)) {
				return false;
			}
			final SnapshotKey that = (SnapshotKey) o;
			final DataSource thisDataSource = this.dataSource.get();
			return thisDataSource != null && thisDataSource == that.dataSource.get() && this.hash == that.hash &&
				this.storageType == that.storageType && this.platform == that.platform;
		}

		@Override
		public int hashCode() {
			return this.hash;
		}
	}

	/**
	 * Identifies a classpath scan: the class loader by identity, the scanning type and the location.
	 */
	private static final class ResourceKey {
		private final ClassLoader classLoader;
		private final Class<?> scannerType;
		private final String location;

		private ResourceKey(@NonNull ClassLoader classLoader, @NonNull Class<?> scannerType, @NonNull String location) {
			this.classLoader = classLoader;
			this.scannerType = scannerType;
			this.location = location;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof ResourceKey)) {
				return false;
			}
			final ResourceKey that = (ResourceKey) o;
			return this.classLoader == that.classLoader && this.scannerType == that.scannerType &&
				this.location.equals(that.location);
		}

		@Override
		public int hashCode() {
			return 31 * (31 * System.identityHashCode(this.classLoader) + this.scannerType.hashCode()) + this.location.hashCode();
		}
	}

}
