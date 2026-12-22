package com.naura.rfq.model.dto;

import java.util.List;

public record MergeRequirementsRequest(List<Item> items, String title, String customerClauseNo) {
    public record Item(String id, Long version) {
    }
}
