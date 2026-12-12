package com.dataagent.model.git;

import java.util.List;

public record GitListData(List<GitListEntry> entries, Integer nextOffset) {}
