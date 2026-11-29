package one.edee.darwin.integrate.h2;

import one.edee.darwin.integrate.IntegrationTestStartupCache;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestStartupCache} on H2.
 */
@ActiveProfiles("H2")
public class IntegrationTestH2StartupCache extends IntegrationTestStartupCache {

}
