package one.edee.darwin.utils;

import one.edee.darwin.model.Platform;
import one.edee.darwin.resources.DefaultResourceAccessor;
import one.edee.darwin.resources.ScriptableResourceAccessor;
import one.edee.darwin.storage.DefaultDatabaseDarwinStorage;
import one.edee.darwin.storage.StorageSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationListener;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.File;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The startup cache keeps what Darwin reads repeatedly only while the root application context starts - that is while
 * it is active and its configuration is not frozen yet - and at most five minutes since its last use.
 */
public class StartupCacheTest {
	private static final String DARWIN_SQL = "classpath:/META-INF/darwin/sql/";

	private final AtomicLong now = new AtomicLong(TimeUnit.DAYS.toNanos(1));
	private StartingRootContext root;
	private CountingResourceContext module;

	@BeforeEach
	public void setUp() {
		StartupCache.clear();
		StartupCache.setClock(this.now::get);
		this.root = startingRoot();
		this.module = new CountingResourceContext(this.root);
	}

	@AfterEach
	public void tearDown() {
		StartupCache.clear();
		StartupCache.setClock(System::nanoTime);
		this.root.close();
	}

	@Test
	public void shouldScanClasspathOnceWhileRootStarts() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);

		final Resource[] first = accessor.getSortedResourceList(Platform.H2);
		final Resource[] second = accessor.getSortedResourceList(Platform.H2);

		assertTrue(first.length > 0);
		assertEquals(first.length, second.length);
		assertEquals(1, this.module.getResourceLookups(), "The classpath must be scanned only once while the root context starts");
	}

	@Test
	public void shouldScanClasspathEveryTimeOutsideStart() {
		final CountingResourceContext standalone = new CountingResourceContext(null);
		final DefaultResourceAccessor accessor = darwinScripts(standalone);

		accessor.getSortedResourceList(Platform.H2);
		accessor.getSortedResourceList(Platform.H2);

		assertEquals(2, standalone.getResourceLookups(), "A refreshed context has its configuration frozen - nothing is cached");
		assertFalse(StartupCache.isActive());
	}

	@Test
	public void shouldReturnCopiesOfCachedScan() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);

		final Resource[] first = accessor.getSortedResourceList(Platform.H2);
		final Resource firstResource = first[0];
		first[0] = null;
		final Resource[] second = accessor.getSortedResourceList(Platform.H2);

		assertNotSame(first, second);
		assertEquals(firstResource, second[0], "A caller must not change the cached list");
	}

	@Test
	public void shouldScanOtherLocationsEveryTime() throws Exception {
		final URL fixture = getClass().getResource("/META-INF/darwin/sql-test/clusterLock/");
		final String location = "file:" + new File(fixture.toURI()).getAbsolutePath() + "/";
		final DefaultResourceAccessor accessor = new DefaultResourceAccessor(this.module, "UTF-8", location);

		final Resource[] first = accessor.getSortedResourceList(Platform.H2);
		accessor.getSortedResourceList(Platform.H2);

		assertEquals(2, first.length);
		assertEquals(2, this.module.getResourceLookups(), "Only classpath locations are cached");
	}

	@Test
	public void shouldScanEveryTimeWithAccessorSubclass() {
		final DefaultResourceAccessor accessor = new DefaultResourceAccessor(this.module, "UTF-8", DARWIN_SQL) {};

		accessor.getSortedResourceList(Platform.H2);
		accessor.getSortedResourceList(Platform.H2);

		assertEquals(2, this.module.getResourceLookups(), "A subclass may scan differently, its scans must not be shared");
	}

	@Test
	public void shouldScanClasspathOnceWithScriptableAccessor() {
		final ScriptableResourceAccessor accessor = new ScriptableResourceAccessor(this.module, "UTF-8", DARWIN_SQL);

		accessor.getSortedResourceList(Platform.H2);
		accessor.getSortedResourceList(Platform.H2);

		assertEquals(1, this.module.getResourceLookups(), "The scriptable accessor scans as the default one, its scans must be shared");
	}

	@Test
	public void shouldScanClasspathOnceWithClasspathAllLocation() {
		final DefaultResourceAccessor accessor = new DefaultResourceAccessor(this.module, "UTF-8", "classpath*:/META-INF/darwin/sql/");

		final Resource[] first = accessor.getSortedResourceList(Platform.H2);
		final Resource[] second = accessor.getSortedResourceList(Platform.H2);

		assertTrue(first.length > 0);
		// the root of a classpath* scan is resolved by the class loader, not by the context - a repeated scan would
		// return new resource objects
		assertSame(first[0], second[0], "A classpath* location must be scanned only once while the root context starts");
	}

	@Test
	public void shouldReleaseCacheWhenRootCloses() {
		darwinScripts(this.module).getSortedResourceList(Platform.H2);
		assertTrue(StartupCache.isActive());

		this.root.close();

		assertFalse(StartupCache.isActive(), "A failed start closes the root context, the cache must be released");
	}

	@Test
	public void shouldIgnoreClosedChildContext() {
		darwinScripts(this.module).getSortedResourceList(Platform.H2);

		new CountingResourceContext(this.root).close();

		assertTrue(StartupCache.isActive(), "Closing a child context must not release the cache of the starting root");
	}

	@Test
	public void shouldReleaseCacheOnFirstEventAfterStartFinished() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);
		accessor.getSortedResourceList(Platform.H2);

		this.root.finishStart();

		assertFalse(StartupCache.isActive(), "The cache must be released as soon as the root context reports the finished start");
		accessor.getSortedResourceList(Platform.H2);
		assertEquals(2, this.module.getResourceLookups());
	}

	@Test
	public void shouldReleaseCacheOnNextUseWhenStartFinishedWithoutEvent() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);
		accessor.getSortedResourceList(Platform.H2);

		this.root.getBeanFactory().freezeConfiguration();
		accessor.getSortedResourceList(Platform.H2);

		assertEquals(2, this.module.getResourceLookups(), "A frozen configuration ends the start even when no event reports it");
		assertFalse(StartupCache.isActive());
	}

	@Test
	public void shouldKeepCacheOfStartingRootWhenStandaloneContextReads() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);
		accessor.getSortedResourceList(Platform.H2);

		darwinScripts(new CountingResourceContext(null)).getSortedResourceList(Platform.H2);
		accessor.getSortedResourceList(Platform.H2);

		assertTrue(StartupCache.isActive());
		assertEquals(1, this.module.getResourceLookups(), "A context outside the start must not release the cache of the starting root");
	}

	@Test
	public void shouldExpireFiveMinutesAfterLastUse() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);
		accessor.getSortedResourceList(Platform.H2);

		this.now.addAndGet(TimeUnit.MINUTES.toNanos(4));
		accessor.getSortedResourceList(Platform.H2);
		this.now.addAndGet(TimeUnit.MINUTES.toNanos(4));
		accessor.getSortedResourceList(Platform.H2);
		assertEquals(1, this.module.getResourceLookups(), "Every use postpones the expiration");

		this.now.addAndGet(TimeUnit.MINUTES.toNanos(5) + 1);
		accessor.getSortedResourceList(Platform.H2);
		assertEquals(2, this.module.getResourceLookups(), "Five minutes after the last use the classpath must be scanned again");
	}

	@Test
	public void shouldRegisterSingleListenerPerRoot() {
		final DefaultResourceAccessor accessor = darwinScripts(this.module);
		accessor.getSortedResourceList(Platform.H2);
		this.now.addAndGet(TimeUnit.MINUTES.toNanos(6));
		accessor.getSortedResourceList(Platform.H2);

		int listeners = 0;
		for (ApplicationListener<?> listener : this.root.getApplicationListeners()) {
			if (listener.getClass().getName().startsWith(StartupCache.class.getName())) {
				listeners++;
			}
		}
		assertEquals(1, listeners, "Spring cannot remove a listener, every root must get only one");
	}

	@Test
	public void shouldReplaceCacheWhenAnotherRootStarts() {
		final StartingRootContext anotherRoot = startingRoot();
		try {
			final CountingResourceContext anotherModule = new CountingResourceContext(anotherRoot);
			darwinScripts(this.module).getSortedResourceList(Platform.H2);

			darwinScripts(anotherModule).getSortedResourceList(Platform.H2);
			darwinScripts(this.module).getSortedResourceList(Platform.H2);

			assertEquals(1, anotherModule.getResourceLookups());
			assertEquals(2, this.module.getResourceLookups());
		} finally {
			anotherRoot.close();
		}
	}

	@Test
	public void shouldKeepSnapshotUntilInvalidated() {
		final DataSource dataSource = new DriverManagerDataSource();
		final StorageSnapshot snapshot = emptySnapshot();
		final CountingLoader loader = new CountingLoader(snapshot);

		assertSame(snapshot, snapshot(dataSource, loader));
		assertSame(snapshot, snapshot(dataSource, loader));
		assertEquals(1, loader.loads.get());

		StartupCache.invalidateSnapshots();
		assertSame(snapshot, snapshot(dataSource, loader));
		assertEquals(2, loader.loads.get(), "An update under the lock changes the database, the state must be read again");
	}

	@Test
	public void shouldNotUseSnapshotReadWhileDatabaseChanged() {
		final DataSource dataSource = new DriverManagerDataSource();
		final StorageSnapshot snapshot = emptySnapshot();
		final AtomicInteger loads = new AtomicInteger();
		final Supplier<StorageSnapshot> loaderRacingWithUpdate = () -> {
			if (loads.incrementAndGet() == 1) {
				// an update under the lock finishes while the state is being read
				StartupCache.invalidateSnapshots();
			}
			return snapshot;
		};

		assertNull(snapshot(dataSource, loaderRacingWithUpdate), "A state read while the database changed may be out of date");
		assertSame(snapshot, snapshot(dataSource, loaderRacingWithUpdate));
		assertEquals(2, loads.get(), "The state read while the database changed must not be kept either");
	}

	@Test
	public void shouldNotUseSnapshotReadWhileCacheWasReleased() {
		final DataSource dataSource = new DriverManagerDataSource();
		final StorageSnapshot snapshot = emptySnapshot();
		final AtomicInteger loads = new AtomicInteger();
		final Supplier<StorageSnapshot> loaderRacingWithClear = () -> {
			if (loads.incrementAndGet() == 1) {
				// a test deletes records of the Darwin tables and clears the cache while the state is being read
				StartupCache.clear();
			}
			return snapshot;
		};

		assertNull(snapshot(dataSource, loaderRacingWithClear), "A state read while the cache was released may be out of date");
		assertSame(snapshot, snapshot(dataSource, loaderRacingWithClear));
		assertEquals(2, loads.get());
	}

	@Test
	public void shouldRememberUnavailableSnapshotUntilInvalidated() {
		final DataSource dataSource = new DriverManagerDataSource();
		final CountingLoader loader = new CountingLoader(null);

		assertNull(snapshot(dataSource, loader));
		assertNull(snapshot(dataSource, loader));
		assertEquals(1, loader.loads.get(), "Missing infrastructure tables must not be probed by every Darwin instance");

		StartupCache.invalidateSnapshots();
		assertNull(snapshot(dataSource, loader));
		assertEquals(2, loader.loads.get());
	}

	@Test
	public void shouldKeepSnapshotPerDataSource() {
		final CountingLoader loader = new CountingLoader(emptySnapshot());

		snapshot(new DriverManagerDataSource(), loader);
		snapshot(new DriverManagerDataSource(), loader);

		assertEquals(2, loader.loads.get());
	}

	@Test
	public void shouldNotKeepDataSourceOfSnapshotInMemory() throws InterruptedException {
		final WeakReference<DataSource> dataSource = snapshotOfDataSourceNobodyElseHolds();

		for (int i = 0; i < 50 && dataSource.get() != null; i++) {
			System.gc();
			Thread.sleep(10);
		}

		assertTrue(StartupCache.isActive());
		assertNull(dataSource.get(), "A cache left over after its start must not keep the data source - and all it refers to - in memory");
	}

	@Test
	public void shouldNotReadSnapshotOutsideStart() {
		final CountingResourceContext standalone = new CountingResourceContext(null);
		final CountingLoader loader = new CountingLoader(emptySnapshot());

		assertNull(StartupCache.getSnapshot(standalone, new DriverManagerDataSource(), DefaultDatabaseDarwinStorage.class, Platform.H2, loader));

		assertEquals(0, loader.loads.get(), "Outside the start the state of all components must not be read at all");
	}

	private StorageSnapshot snapshot(DataSource dataSource, Supplier<StorageSnapshot> loader) {
		return StartupCache.getSnapshot(this.module, dataSource, DefaultDatabaseDarwinStorage.class, Platform.H2, loader);
	}

	/**
	 * Reads a snapshot for a data source that only the returned weak reference refers to after the call.
	 */
	private WeakReference<DataSource> snapshotOfDataSourceNobodyElseHolds() {
		final DataSource dataSource = new DriverManagerDataSource();
		assertNotNull(snapshot(dataSource, new CountingLoader(emptySnapshot())));
		return new WeakReference<>(dataSource);
	}

	private static StorageSnapshot emptySnapshot() {
		return new StorageSnapshot(Platform.H2, Collections.emptyMap(), Collections.emptyMap());
	}

	private static StartingRootContext startingRoot() {
		final StartingRootContext root = new StartingRootContext();
		root.refresh();
		return root;
	}

	private static DefaultResourceAccessor darwinScripts(CountingResourceContext context) {
		return new DefaultResourceAccessor(context, "UTF-8", DARWIN_SQL);
	}

	private static class CountingLoader implements Supplier<StorageSnapshot> {
		private final AtomicInteger loads = new AtomicInteger();
		private final StorageSnapshot snapshot;

		CountingLoader(StorageSnapshot snapshot) {
			this.snapshot = snapshot;
		}

		@Override
		public StorageSnapshot get() {
			this.loads.incrementAndGet();
			return this.snapshot;
		}
	}

}
