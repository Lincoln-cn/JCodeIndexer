package com.sodlinken.jindexer.config;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * auto_index_on_start 开关：布尔值解析（严格）与环境变量覆盖（优先级最高）。
 */
class ConfigLoaderAutoIndexTest {

    @Test
    void parsesCommonBooleanSwitchForms() {
        assertTrue(ConfigLoader.parseBooleanSwitch("true"));
        assertTrue(ConfigLoader.parseBooleanSwitch(" TRUE "));
        assertTrue(ConfigLoader.parseBooleanSwitch("1"));
        assertTrue(ConfigLoader.parseBooleanSwitch("yes"));
        assertTrue(ConfigLoader.parseBooleanSwitch("On"));

        assertFalse(ConfigLoader.parseBooleanSwitch("false"));
        assertFalse(ConfigLoader.parseBooleanSwitch(" False "));
        assertFalse(ConfigLoader.parseBooleanSwitch("0"));
        assertFalse(ConfigLoader.parseBooleanSwitch("no"));
        assertFalse(ConfigLoader.parseBooleanSwitch("OFF"));
    }

    @Test
    void rejectsUnknownValuesInsteadOfTreatingThemAsFalse() {
        assertNull(ConfigLoader.parseBooleanSwitch(null));
        assertNull(ConfigLoader.parseBooleanSwitch(""));
        assertNull(ConfigLoader.parseBooleanSwitch("   "));
        assertNull(ConfigLoader.parseBooleanSwitch("maybe"));
        assertNull(ConfigLoader.parseBooleanSwitch("2"));
    }

    @Test
    void envFalseOverridesDefaultTrue() {
        Config config = new Config();
        assertTrue(config.isAutoIndexOnStart(), "默认值必须保持 true（向后兼容）");

        ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "false"));

        assertFalse(config.isAutoIndexOnStart(), "INDEXER_AUTO_INDEX_ON_START=false 应关闭自动索引");
    }

    @Test
    void envTrueOverridesConfigFalse() {
        Config config = new Config();
        config.setAutoIndexOnStart(false);

        ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "true"));

        assertTrue(config.isAutoIndexOnStart(), "环境变量优先级最高");
    }

    @Test
    void invalidOrBlankEnvValueLeavesConfigUntouched() {
        Config config = new Config();
        config.setAutoIndexOnStart(false);
        ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "banana"));
        assertFalse(config.isAutoIndexOnStart(), "无法识别的环境变量值不应被当作 false/true 生效");

        Config config2 = new Config();
        ConfigLoader.applyEnvironmentOverrides(config2, Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "  "));
        assertTrue(config2.isAutoIndexOnStart(), "空白值应忽略，保持 yaml/默认值");
    }

    @Test
    void envMapOverloadStillAppliesOtherOverrides() {
        Config config = new Config();
        Map<String, String> env = new HashMap<>();
        env.put("INDEXER_THREADS", "6");
        env.put("INDEXER_LOG_LEVEL", "DEBUG");
        ConfigLoader.applyEnvironmentOverrides(config, env);
        assertEquals(6, config.getIndexingThreads());
        assertEquals("DEBUG", config.getLogLevel());
    }

    @Test
    void envKeyNameAndDefaultAreStableContractForPlugin() {
        assertEquals("INDEXER_AUTO_INDEX_ON_START", ConfigLoader.ENV_AUTO_INDEX_ON_START);
        assertTrue(new Config().isAutoIndexOnStart());
    }
}
