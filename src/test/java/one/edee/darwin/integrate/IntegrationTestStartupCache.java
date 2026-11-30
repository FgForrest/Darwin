package one.edee.darwin.integrate;

import one.edee.darwin.AbstractDarwinTest;
import one.edee.darwin.Darwin;
import one.edee.darwin.DarwinBuilder;
import one.edee.darwin.exception.ProcessIsLockedException;
import one.edee.darwin.locker.Locker;
import one.edee.darwin.model.Platform;
import one.edee.darwin.resources.DefaultResourceAccessor;
import one.edee.darwin.resources.DefaultResourceMatcher;
import one.edee.darwin.resources.ResourcePatchMediator;
import one.edee.darwin.spring.DarwinConfiguration;
import one.edee.darwin.storage.DefaultDatabaseDarwinStorage;
import one.edee.darwin.storage.DefaultDatabaseStorageChecker;
import one.edee.darwin.storage.StorageSnapshot;
import one.edee.darwin.utils.DarwinTestHelper;
import one.edee.darwin.utils.StartingRootContext;
import one.edee.darwin.utils.StartupCache;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.lang.Nullable;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * While an application of many contexts starts, the Darwin of every context must recognize an up-to-date component
 * from the state of all components read at once, without asking the database for each of them. Whatever that state
 * does not confirm is checked in the database as before, and once the start has finished Darwin asks the database
 * again.
 * <p>
 * The tests share one application context (see {@link AbstractClusterLockComponentTest} for why); after each of them
 * the records of the test components are deleted, the infrastructure tables and the records of Darwin itself stay.
 */
@ContextConfiguration(
	classes = {
		DarwinConfiguration.class
	}
)
@DirtiesContext
public abstract class IntegrationTestStartupCache extends AbstractDarwinTest {
	private static final String FIXTURES = "classpath:/META-INF/darwin/sql-test/startupCache/";
	private static final String COMPONENT_A = "startup_cache_a";
	private static final String COMPONENT_B = "startup_cache_b";
	/** Beginnings of the two queries that read the state of all components. */
	private static final String[] QUERIES_OF_ALL_COMPONENTS = {
		"SELECT component, version FROM DARWIN", "SELECT componentName, patchName FROM DARWIN_PATCH"
	};
	/** Beginning of the query of the stored version of a single component. */
	private static final String VERSION_QUERY = "select version from DARWIN where component";

	@Autowired private DataSource dataSource;
	@Autowired private PlatformTransactionManager transactionManager;
	@Autowired private ApplicationContext applicationContext;

	private RecordingDataSource recordingDataSource;
	private TestLocker locker;
	private StartingRootContext root;

	@BeforeEach
	public void setUp() {
		// the Darwin of the test context has created the infrastructure tables
		StartupCache.clear();
		this.recordingDataSource = new RecordingDataSource(this.dataSource);
		this.locker = new TestLocker();
		this.locker.setApplicationContext(this.applicationContext);
		this.locker.setSkipIfDataSourceNotPresent(true);
		// the lock of another node is never released in these tests, there is no point in waiting for it
		this.locker.setRetryTimes(1);
		this.locker.afterPropertiesSet();

		// the child contexts get the beans of the root context
		this.root = new StartingRootContext();
		registerRootBeans(this.root);
		this.root.refresh();
	}

	@AfterEach
	public void tearDown() {
		this.root.close();
		StartupCache.clear();
		getJdbcTemplate().update("DELETE FROM DARWIN_LOCK");
		getJdbcTemplate().update(
			"DELETE FROM DARWIN_SQL WHERE patchId IN (SELECT id FROM DARWIN_PATCH WHERE componentName <> ?)",
			Darwin.DARWIN_COMPONENT_NAME
		);
		getJdbcTemplate().update("DELETE FROM DARWIN_PATCH WHERE componentName <> ?", Darwin.DARWIN_COMPONENT_NAME);
		getJdbcTemplate().update("DELETE FROM DARWIN WHERE component <> ?", Darwin.DARWIN_COMPONENT_NAME);
	}

	@AfterAll
	public static void dropInfrastructureTables(@Autowired DataSource dataSource) {
		DarwinTestHelper.deleteAllInfrastructuralPages(new JdbcTemplate(dataSource));
	}

	@Test
	public void shouldStartUpToDateComponentWithoutAskingDatabase() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_B, "1.1", "componentB");
		startComponent(COMPONENT_A, "1.1", "componentA");
		assertTrue(this.recordingDataSource.countQueriesOfAllComponents() > 0, "The state of all components must have been read");
		resetCounters();

		startComponent(COMPONENT_B, "1.1", "componentB");

		assertEquals(Collections.emptyList(), this.recordingDataSource.statements, "An up-to-date component must not query the database while the application starts");
		assertEquals(0, this.locker.leases.get());
		assertEquals(2, finishedPatchCount(COMPONENT_B));
	}

	/**
	 * An application of modules starts every module in its own child context of the root - some modules with a nested
	 * context of their own - and keeps all of them open. A module declares its Darwin as a bean, so the Darwin runs
	 * while the context of the module is being refreshed, when the configuration of that context is already frozen.
	 * The state of all components must still be read once for all modules: the start is recognized from the root,
	 * not from the context of the module.
	 */
	@Test
	public void shouldShareStateOfAllComponentsAmongModuleContexts() {
		// a previous start of the application has created both components
		final GenericApplicationContext previousStart = new GenericApplicationContext();
		registerRootBeans(previousStart);
		previousStart.refresh();
		try {
			startComponent(previousStart, COMPONENT_A, "1.1", "componentA");
			startComponent(previousStart, COMPONENT_B, "1.1", "componentB");
		} finally {
			previousStart.close();
		}
		resetCounters();

		final List<ConfigurableApplicationContext> modules = new ArrayList<>();
		try {
			final ConfigurableApplicationContext moduleA = startModule(this.root, COMPONENT_A, "componentA", null);
			modules.add(moduleA);
			assertEquals(2, this.recordingDataSource.countQueriesOfAllComponents(), "The first module must read the state of all components once");
			resetCounters();

			modules.add(startModule(this.root, COMPONENT_B, "componentB", null));
			// a nested context whose patch resources are not loaded through an application context
			modules.add(startModule(moduleA, COMPONENT_B, "componentB", new DefaultResourceLoader()));

			assertEquals(Collections.emptyList(), this.recordingDataSource.statements, "Modules started after the first one must not query the database");
			assertEquals(0, this.locker.leases.get());
		} finally {
			for (int i = modules.size() - 1; i >= 0; i--) {
				modules.get(i).close();
			}
		}
	}

	@Test
	public void shouldCheckDatabaseWhenStateReadAtStartDoesNotConfirmComponent() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_A, "1.1", "componentA");
		// another node creates the component after this node has read the state of all components
		createOnAnotherNode(COMPONENT_B, "1.1", "create.sql", "patch_1.1.sql");
		resetCounters();

		startComponent(COMPONENT_B, "1.1", "componentB");

		assertTrue(this.recordingDataSource.statements.size() > 0, "What the state read at start does not confirm must be checked in the database");
		assertEquals(0, this.locker.leases.get(), "A component already updated by another node must not take the lock");
	}

	@Test
	public void shouldNotConfirmComponentWithBlankStoredVersion() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_B, "1.1", "componentB");
		getJdbcTemplate().update("UPDATE DARWIN SET version = ' ' WHERE component = ?", COMPONENT_B);
		// the state of all components is read after the change
		StartupCache.invalidateSnapshots();

		final GenericApplicationContext context = new GenericApplicationContext(this.root);
		context.refresh();
		final StorageSnapshot snapshot;
		try {
			final Darwin darwin = createDarwin(context, COMPONENT_B, "1.1", "componentB");
			darwin.initDefaults();
			snapshot = darwin.getDarwinStorage().getStartupSnapshot();
		} finally {
			context.close();
		}

		assertNotNull(snapshot, "The state of all components must be read while the root context starts");
		assertNotNull(snapshot.getVersion(COMPONENT_A));
		assertNull(snapshot.getVersion(COMPONENT_B), "A blank stored version means no version - only the database may decide about the component");
	}

	@Test
	public void shouldAskDatabaseAsBeforeOnceStartHasFinished() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_A, "1.1", "componentA");
		final GenericApplicationContext standaloneRoot = new GenericApplicationContext();
		registerRootBeans(standaloneRoot);
		standaloneRoot.refresh();
		resetCounters();
		startComponent(standaloneRoot, COMPONENT_A, "1.1", "componentA");
		final int statementsOutsideStart = this.recordingDataSource.statements.size();
		standaloneRoot.close();

		this.root.finishStart();
		resetCounters();
		startComponent(COMPONENT_A, "1.1", "componentA");

		assertTrue(statementsOutsideStart > 0);
		assertEquals(statementsOutsideStart, this.recordingDataSource.statements.size(), "After the start Darwin must ask the database exactly as before");
		assertEquals(0, this.recordingDataSource.countQueriesOfAllComponents(), "After the start the state of all components must not be read");
		assertEquals(0, this.locker.leases.get());
	}

	@Test
	public void shouldReadStateAgainAfterUpdateUnderLock() {
		startComponent(COMPONENT_B, "1.1", "componentB");
		startComponent(COMPONENT_A, "1.1", "componentA");
		resetCounters();

		startComponent(COMPONENT_B, "1.2", "componentBUpgraded");
		assertTrue(this.locker.leases.get() > 0, "The new patch must be applied under the lock");
		startComponent(COMPONENT_B, "1.2", "componentBUpgraded");
		resetCounters();
		startComponent(COMPONENT_B, "1.2", "componentBUpgraded");

		assertEquals(Collections.emptyList(), this.recordingDataSource.statements, "The state must be read again after the update");
		assertEquals(0, this.locker.leases.get());
		assertEquals(3, finishedPatchCount(COMPONENT_B));
	}

	@Test
	public void shouldStartWhenAnotherNodeFinishesUpdateWhileKeepingLock() throws ProcessIsLockedException {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_A, "1.1", "componentA");
		// another node holds the update lock of the component and creates it while this node waits for the lock
		this.locker.leaseProcess(COMPONENT_B + ":darwinProcess", LocalDateTime.now().plusMinutes(10));
		final AtomicBoolean anotherNodeFinished = new AtomicBoolean();
		this.locker.beforeNextLease = () -> {
			createOnAnotherNode(COMPONENT_B, "1.1", "create.sql", "patch_1.1.sql");
			anotherNodeFinished.set(true);
		};
		resetCounters();

		// the last confirmation must ask the database - the state read at start does not know the component
		startComponent(COMPONENT_B, "1.1", "componentB");

		assertTrue(this.locker.leases.get() > 0, "This node must try to take the lock");
		assertTrue(anotherNodeFinished.get(), "The other node must finish while this node waits for the lock");
		assertEquals(2, finishedPatchCount(COMPONENT_B));
	}

	@Test
	public void shouldCheckEveryComponentWhenStateCannotBeRead() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		this.recordingDataSource.failQueriesOfAllComponents = true;
		resetCounters();

		startComponent(COMPONENT_A, "1.1", "componentA");
		assertEquals(1, this.recordingDataSource.countQueriesOfAllComponents(), "The state of all components must have been tried");
		resetCounters();
		startComponent(COMPONENT_A, "1.1", "componentA");

		assertEquals(0, this.recordingDataSource.countQueriesOfAllComponents(), "A failed read must be remembered, not repeated by every Darwin instance");
		assertEquals(2, this.recordingDataSource.countVersionQueries(), "Darwin itself and the component must both be checked in the database");
		assertEquals(0, this.locker.leases.get());
	}

	@Test
	public void shouldAskDatabaseInsideTransaction() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_A, "1.1", "componentA");
		resetCounters();

		// the state read inside a transaction could contain its uncommitted changes
		new TransactionTemplate(this.transactionManager).execute(status -> {
			startComponent(COMPONENT_A, "1.1", "componentA");
			return null;
		});

		assertTrue(this.recordingDataSource.statements.size() > 0, "Inside a transaction every component must be checked in the database");
		assertEquals(0, this.recordingDataSource.countQueriesOfAllComponents());
	}

	@Test
	public void shouldAskDatabaseWithStorageSubclass() {
		startComponent(COMPONENT_A, "1.1", "componentA");
		startComponent(COMPONENT_A, "1.1", "componentA");
		resetCounters();

		final GenericApplicationContext context = new GenericApplicationContext(this.root);
		context.refresh();
		try {
			final Darwin darwin = createDarwin(context, COMPONENT_A, "1.1", "componentA");
			darwin.initDefaults();
			// a subclass may read other tables - it must not get the state read by the default storage
			final DefaultDatabaseDarwinStorage storage = new DefaultDatabaseDarwinStorage(darwin.getResourceMatcher(), darwin.getStorageChecker()) {};
			storage.setDataSource(this.recordingDataSource);
			storage.setTransactionManager(this.transactionManager);
			storage.setResourceLoader(context);
			darwin.setDarwinStorage(storage);

			darwin.evolve();
		} finally {
			context.close();
		}

		assertTrue(this.recordingDataSource.statements.size() > 0, "A storage subclass must check its component in the database");
		assertEquals(0, this.recordingDataSource.countQueriesOfAllComponents(), "A storage subclass must not read the state of all components");
		assertEquals(0, this.locker.leases.get());
	}

	private void registerRootBeans(GenericApplicationContext rootContext) {
		rootContext.getBeanFactory().registerSingleton("dataSource", this.recordingDataSource);
		rootContext.getBeanFactory().registerSingleton("transactionManager", this.transactionManager);
		rootContext.getBeanFactory().registerSingleton("locker", this.locker);
	}

	private void startComponent(String componentName, String version, String fixture) {
		startComponent(this.root, componentName, version, fixture);
	}

	/**
	 * Starts a child context of the root with Darwin of the component, as an application of many contexts does.
	 */
	private static void startComponent(ApplicationContext root, String componentName, String version, String fixture) {
		final GenericApplicationContext context = new GenericApplicationContext(root);
		context.refresh();
		try {
			createDarwin(context, componentName, version, fixture).evolve();
		} finally {
			context.close();
		}
	}

	/**
	 * Starts a module as an application of modules does: a context of its own with the Spring configuration of Darwin
	 * and the Darwin of the module declared as a bean, which runs while the context is being refreshed.
	 *
	 * @param resourceLoader loader of the patch resources of the module, null for the context of the module
	 */
	private static ConfigurableApplicationContext startModule(
		ApplicationContext parent, String componentName, String fixture, @Nullable ResourceLoader resourceLoader
	) {
		final AnnotationConfigApplicationContext module = new AnnotationConfigApplicationContext();
		module.setParent(parent);
		module.register(DarwinConfiguration.class);
		module.registerBean(componentName + "Darwin", Darwin.class, () -> {
			final Darwin darwin = new DarwinBuilder(module, componentName, "1.1")
				.withResourceAccessor(new DefaultResourceAccessor(
					resourceLoader == null ? module : resourceLoader, "UTF-8", FIXTURES + fixture + "/"
				))
				.build();
			darwin.setWaitForLockInMilliseconds(1);
			return darwin;
		});
		module.refresh();
		return module;
	}

	private static Darwin createDarwin(ApplicationContext context, String componentName, String version, String fixture) {
		final Darwin darwin = new DarwinBuilder(context, componentName, version)
			.withResourceAccessor(new DefaultResourceAccessor(context, "UTF-8", FIXTURES + fixture + "/"))
			.build();
		darwin.setWaitForLockInMilliseconds(1);
		return darwin;
	}

	private void createOnAnotherNode(String componentName, String version, String... patchNames) {
		final DefaultDatabaseStorageChecker checker = new DefaultDatabaseStorageChecker(new ResourcePatchMediator(new DefaultResourceMatcher()));
		checker.setDataSource(this.dataSource);
		checker.setResourceLoader(this.applicationContext);
		checker.setResourceMatcher(new DefaultResourceMatcher());
		final DefaultDatabaseDarwinStorage storage = new DefaultDatabaseDarwinStorage(new DefaultResourceMatcher(), checker);
		storage.setDataSource(this.dataSource);
		storage.setResourceLoader(this.applicationContext);
		final Platform platform = checker.getPlatform();
		storage.updateVersionDescriptorForComponent(componentName, version);
		for (String patchName : patchNames) {
			storage.markPatchAsFinished(storage.insertPatchToDatabase(patchName, componentName, LocalDateTime.now(), platform));
		}
	}

	private int finishedPatchCount(String componentName) {
		final Integer count = getJdbcTemplate().queryForObject(
			"SELECT COUNT(*) FROM DARWIN_PATCH WHERE componentName = ? AND finishedOn IS NOT NULL",
			Integer.class, componentName
		);
		return count == null ? 0 : count;
	}

	private void resetCounters() {
		this.recordingDataSource.statements.clear();
		this.locker.leases.set(0);
	}

	/**
	 * Records the SQL executed through the data source.
	 */
	private static class RecordingDataSource extends DelegatingDataSource {
		private final List<String> statements = Collections.synchronizedList(new ArrayList<>());
		private volatile boolean failQueriesOfAllComponents;

		RecordingDataSource(DataSource targetDataSource) {
			super(targetDataSource);
		}

		@Override
		public Connection getConnection() throws SQLException {
			return recording(super.getConnection());
		}

		@Override
		public Connection getConnection(String username, String password) throws SQLException {
			return recording(super.getConnection(username, password));
		}

		int countVersionQueries() {
			int count = 0;
			synchronized (this.statements) {
				for (String sql : this.statements) {
					if (sql.trim().startsWith(VERSION_QUERY)) {
						count++;
					}
				}
			}
			return count;
		}

		int countQueriesOfAllComponents() {
			int count = 0;
			synchronized (this.statements) {
				for (String sql : this.statements) {
					if (isQueryOfAllComponents(sql)) {
						count++;
					}
				}
			}
			return count;
		}

		private Connection recording(Connection connection) {
			return (Connection) Proxy.newProxyInstance(
				Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
				(proxy, method, args) -> {
					if (method.getName().startsWith("prepare") && args != null && args[0] instanceof String) {
						record((String) args[0]);
					}
					final Object result = invoke(connection, method, args);
					return result instanceof Statement && "createStatement".equals(method.getName()) ?
						recording((Statement) result) : result;
				}
			);
		}

		private Statement recording(Statement statement) {
			return (Statement) Proxy.newProxyInstance(
				Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
				(proxy, method, args) -> {
					if (method.getName().startsWith("execute") && args != null && args.length > 0 && args[0] instanceof String) {
						record((String) args[0]);
					}
					return invoke(statement, method, args);
				}
			);
		}

		private void record(String sql) throws SQLException {
			this.statements.add(sql);
			if (this.failQueriesOfAllComponents && isQueryOfAllComponents(sql)) {
				throw new SQLTimeoutException("Simulated timeout of " + sql);
			}
		}

		private static boolean isQueryOfAllComponents(String sql) {
			for (String query : QUERIES_OF_ALL_COMPONENTS) {
				if (sql.trim().startsWith(query)) {
					return true;
				}
			}
			return false;
		}

		private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
			try {
				return method.invoke(target, args);
			} catch (InvocationTargetException ex) {
				throw ex.getTargetException();
			}
		}
	}

	/**
	 * Counts the attempts to lease the update lock and lets another node work right before the next one.
	 */
	private static class TestLocker extends Locker {
		private final AtomicInteger leases = new AtomicInteger();
		private volatile Runnable beforeNextLease;

		@Override
		public String leaseProcess(String processName, LocalDateTime until, int waitForLockInMilliseconds) throws ProcessIsLockedException {
			this.leases.incrementAndGet();
			final Runnable anotherNode = this.beforeNextLease;
			if (anotherNode != null) {
				this.beforeNextLease = null;
				anotherNode.run();
			}
			return super.leaseProcess(processName, until, waitForLockInMilliseconds);
		}
	}

}
