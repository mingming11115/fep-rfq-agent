package com.naura.rfq.model.dto;

import java.util.List;

public record BatchExcludeRequirementsRequest(List<Item> items, String reason) {
    public record Item(String id, Long version) {
    }
}
