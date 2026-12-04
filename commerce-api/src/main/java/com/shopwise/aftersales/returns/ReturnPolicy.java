package com.shopwise.aftersales.returns;

import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

final class ReturnPolicy {
    private ReturnPolicy() {}

    static int shippedQuantity(JsonNode snapshot, String lineId) {
        if (!Set.of("paid","partially_refunded").contains(snapshot.path("financial_status").asString("")) ||
            snapshot.hasNonNull("cancelled_at"))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"当前订单状态无法申请退货");
        int shipped=0;
        for (var line:snapshot.path("returnableLines"))
            if (lineId.equals(line.path("id").asString(""))) shipped=line.path("quantity").asInt(0);
        return shipped;
    }
}
