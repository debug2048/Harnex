package com.harnex.model;

/** Exact archive text carried by a model input; attribution alone is not evidence of visibility. */
public record ContextFragment(String scopeId, HistoryReference source, String text, boolean complete) {}
