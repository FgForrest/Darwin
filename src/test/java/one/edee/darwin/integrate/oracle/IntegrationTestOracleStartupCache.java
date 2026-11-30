package one.edee.darwin.integrate.oracle;

import one.edee.darwin.integrate.IntegrationTestStartupCache;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestStartupCache} on Oracle.
 */
@ActiveProfiles("ORACLE")
public class IntegrationTestOracleStartupCache extends IntegrationTestStartupCache {

}
