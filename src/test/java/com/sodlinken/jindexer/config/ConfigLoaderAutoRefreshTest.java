package com.sodlinken.jindexer.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * auto_refresh 开关：默认开启、YAML 严格布尔解析、环境变量覆盖（优先级最高）与非法值显式失败。
 */
class ConfigLoaderAutoRefreshTest {

    @TempDir
    Path projectDir;

    private Config loadWithYaml(String autoRefreshLine) throws IOException {
        Files.writeString(projectDir.resolve("config.yaml"),
            autoRefreshLine + "\nwatch:\n  enabled: false\n", StandardCharsets.UTF_8);
        return ConfigLoader.load(projectDir, projectDir.resolve(".jindexer"));
    }

    @Test
    void defaultsToTrueBothInPojoAndLoadedConfig() {
        assertTrue(new Config().isAutoRefresh(), "auto_refresh 默认必须为 true");
        Config loaded = ConfigLoader.load(projectDir, projectDir.resolve(".jindexer"));
        assertTrue(loaded.isAutoRefresh(), "未配置 auto_refresh 时应保持默认 true");
    }

    @Test
    void yamlBooleanFalseDisablesAndTrueKeepsEnabled() throws IOException {
        assertFalse(loadWithYaml("auto_refresh: false").isAutoRefresh());
        assertTrue(loadWithYaml("auto_refresh: true").isAutoRefresh());
    }

    @Test
    void yamlQuotedStringIsRejectedAsNonBoolean() {
        for (String bad : new String[]{"auto_refresh: \"TRUE\"", "auto_refresh: \" false \"", "auto_refresh: \"true\""}) {
            ConfigException ex = assertThrows(ConfigException.class, () -> loadWithYaml(bad),
                "带引号的字符串不是 YAML 布尔值，必须报 ConfigException: " + bad);
            assertTrue(ex.getMessage().contains("auto_refresh"), "错误信息应指出配置键: " + ex.getMessage());
        }
    }

    @Test
    void yamlNonBooleanValuesThrowConfigException() {
        for (String bad : new String[]{"auto_refresh: \"yes\"", "auto_refresh: \"no\"", "auto_refresh: 1",
            "auto_refresh: 0", "auto_refresh: \"maybe\"", "auto_refresh: [true]", "auto_refresh: {a: true}"}) {
            ConfigException ex = assertThrows(ConfigException.class, () -> loadWithYaml(bad),
                "非布尔 auto_refresh 必须报 ConfigException: " + bad);
            assertTrue(ex.getMessage().contains("auto_refresh"), "错误信息应指出配置键: " + ex.getMessage());
        }
    }

    @Test
    void yamlNullValueIsRejectedNotSilentlyDefaulted() {
        assertThrows(ConfigException.class, () -> loadWithYaml("auto_refresh:"));
    }

    @Test
    void envFalseOverridesDefaultTrue() {
        Config config = new Config();
        ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_REFRESH, "false"));
        assertFalse(config.isAutoRefresh());
        assertEquals("INDEXER_AUTO_REFRESH", ConfigLoader.ENV_AUTO_REFRESH, "环境变量名是对插件的稳定契约");
    }

    @Test
    void envTrueOverridesConfigFalse() {
        Config config = new Config();
        config.setAutoRefresh(false);
        ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_REFRESH, " TRUE "));
        assertTrue(config.isAutoRefresh(), "环境变量优先级高于配置文件");
    }

    @Test
    void envNonBooleanValueThrowsConfigException() {
        for (String bad : new String[]{"yes", "1", "0", "on", "banana"}) {
            Config config = new Config();
            ConfigException ex = assertThrows(ConfigException.class,
                () -> ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_REFRESH, bad)),
                "非法环境变量值必须显式失败: " + bad);
            assertTrue(ex.getMessage().contains("auto_refresh"), ex.getMessage());
        }
    }

    @Test
    void envBlankOrMissingLeavesConfigUntouched() {
        Config config = new Config();
        config.setAutoRefresh(false);
        ConfigLoader.applyEnvironmentOverrides(config, Map.of(ConfigLoader.ENV_AUTO_REFRESH, "   "));
        assertFalse(config.isAutoRefresh(), "空白值应忽略，保持 yaml/默认值");

        Config config2 = new Config();
        ConfigLoader.applyEnvironmentOverrides(config2, Map.of());
        assertTrue(config2.isAutoRefresh());
    }
}
