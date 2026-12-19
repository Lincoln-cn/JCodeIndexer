package com.sodlinken.jindexer.config;

/**
 * 配置文件无法读取、解析或包含非法取值。消息可直接呈现给用户/调用方。
 */
public class ConfigException extends RuntimeException {

    private final String configPath;

    public ConfigException(String configPath, String message) {
        super("配置文件无效" + (configPath == null || configPath.isBlank() ? "" : " (" + configPath + ")") + ": " + message);
        this.configPath = configPath;
    }

    public String getConfigPath() {
        return configPath;
    }
}
