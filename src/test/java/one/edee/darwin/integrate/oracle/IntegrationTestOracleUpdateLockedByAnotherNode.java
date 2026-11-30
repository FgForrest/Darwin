package one.edee.darwin.integrate.oracle;

import one.edee.darwin.integrate.IntegrationTestUpdateLockedByAnotherNode;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestUpdateLockedByAnotherNode} on Oracle.
 */
@ActiveProfiles("ORACLE")
public class IntegrationTestOracleUpdateLockedByAnotherNode extends IntegrationTestUpdateLockedByAnotherNode {

}
