package io.github.joe830507.mercato.payment.internal.gateway;

import java.util.List;

public record SettlementPage(List<SettlementRecord> records, String nextCursor) {

    public SettlementPage {
        records = records == null ? List.of() : List.copyOf(records);
    }
}
