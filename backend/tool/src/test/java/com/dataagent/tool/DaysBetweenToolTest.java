package com.dataagent.tool;

import com.dataagent.model.time.DaysBetweenArguments;
import org.junit.jupiter.api.Test;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;

import static org.junit.jupiter.api.Assertions.*;

class DaysBetweenToolTest {

    @Test
    public void f1(){
        System.out.println(JsonSchemaGenerator.generateForType(DaysBetweenArguments.class));

    }
}