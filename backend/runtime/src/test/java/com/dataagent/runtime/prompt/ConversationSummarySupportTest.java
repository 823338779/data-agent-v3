package com.dataagent.runtime.prompt;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ConversationSummarySupportTest {

    @Test
    public void f1(){
        Encoding TOKENIZER = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
        System.out.println(TOKENIZER.countTokensOrdinary("O200K_BASE 它的计算规则是什么？会根据中文分词吗？"));


    }
}