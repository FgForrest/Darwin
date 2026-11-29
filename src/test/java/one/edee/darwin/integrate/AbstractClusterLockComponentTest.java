package one.edee.darwin.integrate;

import one.edee.darwin.AbstractDarwinTest;
import one.edee.darwin.Darwin;
import one.edee.darwin.DarwinBuilder;
import one.edee.darwin.locker.Locker;
import one.edee.darwin.model.Patch;
import one.edee.darwin.resources.DefaultResourceAccessor;
import one.edee.darwin.resources.ResourceAccessor;
import one.edee.darwin.resources.ResourceAccessorForTest;
import one.edee.darwin.spring.DarwinConfiguration;
import one.edee.darwin.storage.LockStorage;
import one.edee.darwin.utils.DarwinTestHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.function.UnaryOperator;

/**
 * Ancestor of the tests that evolve a component of their own. Darwin evolves its own component without the cluster
 * lock (its stored version stays below the version that introduced the lock), this component is evolved under it.
 * The component consists of {@code create.sql} and {@code patch_2.0.sql}; {@link #LATE_PATCH} comes from another location and
 * plays a patch that the database does not know yet.
 * <p>
 * The tests of a class share one application context - every context of the test configuration keeps its own
 * connection pool open until the JVM ends, which a database with a limited number of server processes (Oracle XE)
 * does not survive per test method. After each test the records and tables of the test components are deleted,
 * the infrastructure tables and the records of Darwin itself stay.
 */
@ContextConfiguration(
	classes = {
		DarwinConfiguration.class
	}
)
@DirtiesContext
public abstract class AbstractClusterLockComponentTest extends AbstractDarwinTest {
	protected static final String COMPONENT = "clusterLockTest";
	protected static final String CURRENT_VERSION = "6.0";
	protected static final String PROCESS_NAME = COMPONENT + ":darwinProcess";
	protected static final String LATE_PATCH = "patch_4.0.sql";
	private static final String RESOURCE_PATH = "classpath:/META-INF/darwin/sql-test/clusterLock/";
	private static final String LATE_PATCH_PATH = "/META-INF/darwin/sql-test/clusterLockLatePatch/";
	private static final String[] COMPONENT_TABLES = {"CLUSTER_LOCK_TEST", "CLUSTER_LOCK_TEST_20", "CLUSTER_LOCK_TEST_40"};

	@Autowired protected ApplicationContext applicationContext;
	@Autowired protected DataSource dataSource;
	@Autowired protected PlatformTransactionManager transactionManager;
	/**
	 * Darwin of the context - it has created the infrastructure tables before the test starts.
	 */
	@Autowired protected Darwin darwin;

	/**
	 * Returns resources of the component, optionally including {@link #LATE_PATCH}.
	 */
	protected ResourceAccessorForTest componentResources(boolean withLatePatch) {
		final ResourceAccessorForTest resourceAccessor = new ResourceAccessorForTest(applicationContext, "UTF-8", RESOURCE_PATH);
		if (withLatePatch) {
			resourceAccessor.setResourcePathForPatch(LATE_PATCH_PATH);
		}
		return resourceAccessor;
	}

	/**
	 * Initializes the locker of a node over the lock storage changed by the decorator.
	 */
	protected <T extends Locker> T initLocker(T locker, UnaryOperator<LockStorage> lockStorageDecorator) {
		final ResourceAccessor darwinResources = new DefaultResourceAccessor(applicationContext, "UTF-8", "classpath:/META-INF/darwin/sql/");
		locker.setApplicationContext(applicationContext);
		locker.setSkipIfDataSourceNotPresent(true);
		locker.setResourceAccessor(darwinResources);
		locker.setLockStorage(
			lockStorageDecorator.apply(
				Locker.createDefaultLockStorage(dataSource, transactionManager, darwinResources, applicationContext)
			)
		);
		locker.afterPropertiesSet();
		return locker;
	}

	/**
	 * Creates Darwin of the component as a node using the locker would run it.
	 */
	protected Darwin componentDarwin(String version, ResourceAccessor resourceAccessor, Locker locker) {
		final Darwin componentDarwin = new DarwinBuilder(applicationContext, COMPONENT, version)
			.withResourceAccessor(resourceAccessor)
			.withLocker(locker)
			.build();
		componentDarwin.initDefaults();
		return componentDarwin;
	}

	/**
	 * Returns the patch of the component of given name.
	 */
	protected Patch patch(Darwin componentDarwin, String patchName) {
		return new Patch(patchName, COMPONENT, componentDarwin.getStorageChecker().getPlatform(), LocalDateTime.now());
	}

	@AfterEach
	public void deleteTestComponents() {
		for (String table : COMPONENT_TABLES) {
			try {
				getJdbcTemplate().execute("DROP TABLE " + table);
			} catch (BadSqlGrammarException ignored) {
				// the test has not created the table
			}
		}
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

}
