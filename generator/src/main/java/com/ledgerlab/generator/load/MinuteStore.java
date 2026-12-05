package com.ledgerlab.generator.load;

import java.time.Instant;
import java.util.List;

public interface MinuteStore {

    void add(List<MinuteCounts> counts);

    List<MinuteCounts> between(Instant first, Instant last);

    void dropBefore(Instant minute);
}
