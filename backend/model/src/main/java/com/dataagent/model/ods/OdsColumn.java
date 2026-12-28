package com.dataagent.model.ods;

public record OdsColumn(String name, int ordinal, String type, boolean nullable, String defaultValue, String comment) {}
