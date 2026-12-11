package com.dataagent.model.time;

/** dateTime 为带偏移的原时间，targetZone 为目标 IANA 时区名称。 */
public record ConvertTimeZoneArguments(String dateTime, String targetZone) { }
