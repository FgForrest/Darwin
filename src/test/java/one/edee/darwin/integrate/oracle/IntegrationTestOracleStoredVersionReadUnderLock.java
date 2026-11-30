package one.edee.darwin.integrate.oracle;

import one.edee.darwin.integrate.IntegrationTestStoredVersionReadUnderLock;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestStoredVersionReadUnderLock} on Oracle.
 */
@ActiveProfiles("ORACLE")
public class IntegrationTestOracleStoredVersionReadUnderLock extends IntegrationTestStoredVersionReadUnderLock {

}
