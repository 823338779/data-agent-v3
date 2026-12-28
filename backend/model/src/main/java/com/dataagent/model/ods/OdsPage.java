package com.dataagent.model.ods;

import java.util.List;

public record OdsPage<T>(List<T> items, int offset, Integer nextOffset) {}
