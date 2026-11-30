package one.edee.darwin.integrate.mysql;

import one.edee.darwin.integrate.IntegrationTestStartupCache;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestStartupCache} on Mysql.
 */
@ActiveProfiles("MYSQL")
public class IntegrationTestMysqlStartupCache extends IntegrationTestStartupCache {

}
