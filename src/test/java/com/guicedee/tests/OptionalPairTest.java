package com.guicedee.tests;

import com.guicedee.client.*;
import com.guicedee.client.utils.GlobalProperties;
import com.guicedee.client.utils.OptionalPair;
import com.guicedee.guicedinjection.GuiceContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class OptionalPairTest {
    @Test
    public void toStringTest() {
        IGuiceContext.registerModule(OptionalPairTest.class);
        GlobalProperties global = IGuiceContext.get(GlobalProperties.class);
    }

    @Test
    public void testOptionalPair() {
        GuiceContext.instance().getConfig().setServiceLoadWithClassPath(true);
        OptionalPair<String, String> op = new OptionalPair<>();
        op.setKey("key");
        op.setValue("value");
        System.out.println(op);
        Assertions.assertEquals("Key[key];Value[value]", op.toString());
    }
}
