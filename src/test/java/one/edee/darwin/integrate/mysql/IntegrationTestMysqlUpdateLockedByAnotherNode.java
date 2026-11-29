package one.edee.darwin.integrate.mysql;

import one.edee.darwin.integrate.IntegrationTestUpdateLockedByAnotherNode;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestUpdateLockedByAnotherNode} on Mysql.
 */
@ActiveProfiles("MYSQL")
public class IntegrationTestMysqlUpdateLockedByAnotherNode extends IntegrationTestUpdateLockedByAnotherNode {

}
