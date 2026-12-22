package fm;

import static org.junit.jupiter.api.Assertions.assertThrows;

import fm.role.Reading;
import org.junit.jupiter.api.Test;

/** An implementation of Reading that predates the replication reads refuses them, rather than failing to compile. */
class ReplicationReadsDefaultTest {

    @Test
    void anImplementationThatPredatesTheReadsRefusesThem() {
        Reading reading = new FakeFlexemarkets(java.util.List.of(), null, null);
        assertThrows(UnsupportedOperationException.class, reading::replicationPackages);
        assertThrows(UnsupportedOperationException.class, () -> reading.replicationPackage("smith62-jbef"));
    }
}
