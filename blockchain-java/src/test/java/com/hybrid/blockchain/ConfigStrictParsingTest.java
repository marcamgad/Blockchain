package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-165] A malformed setting is an error, never a silent default. */
class ConfigStrictParsingTest {

    private static Throwable call(String method, Class<?>[] types, Object... args) throws Exception {
        Method m = Config.class.getDeclaredMethod(method, types);
        m.setAccessible(true);
        try {
            m.invoke(null, args);
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    @Test
    void malformedValuesAreRefused() throws Exception {
        System.setProperty("HC165_INT", "1O1");
        System.setProperty("HC165_BOOL", "flase");
        try {
            assertThat(call("getIntEnv", new Class<?>[]{String.class, int.class}, "HC165_INT", 101))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("HC165_INT");
            assertThat(call("getBooleanEnv", new Class<?>[]{String.class, boolean.class}, "HC165_BOOL", true))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(call("parseNodeRole", new Class<?>[]{String.class}, "gatway"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("NODE_ROLE");
            assertThat(call("getIntEnv", new Class<?>[]{String.class, int.class}, "HC165_UNSET", 7)).as("unset: default").isNull();
        } finally {
            System.clearProperty("HC165_INT");
            System.clearProperty("HC165_BOOL");
        }
    }

    @Test
    void anOutOfRangeNodeKeyIsRefused() {
        String prev = System.getProperty("NODE_PRIVATE_KEY");
        System.setProperty("NODE_PRIVATE_KEY", "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF");   // >= n
        try {
            Throwable t = null;
            try { Config.getNodePrivateKey(); } catch (Throwable e) { t = e; }
            assertThat(t).isInstanceOf(IllegalStateException.class).hasMessageContaining("range");
        } finally {
            if (prev == null) System.clearProperty("NODE_PRIVATE_KEY"); else System.setProperty("NODE_PRIVATE_KEY", prev);
        }
    }
}
