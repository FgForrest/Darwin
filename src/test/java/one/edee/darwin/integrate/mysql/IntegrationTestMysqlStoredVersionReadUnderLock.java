package one.edee.darwin.integrate.mysql;

import one.edee.darwin.integrate.IntegrationTestStoredVersionReadUnderLock;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestStoredVersionReadUnderLock} on Mysql.
 */
@ActiveProfiles("MYSQL")
public class IntegrationTestMysqlStoredVersionReadUnderLock extends IntegrationTestStoredVersionReadUnderLock {

}
