package com.sodlinken.jindexer.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.sodlinken.jindexer.model.ConfigBinding;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 配置键绑定提取单元测试：@ConfigurationProperties 字段/record 组件、字段 @Value、Environment 字面量读取点。
 */
class ConfigBindingExtractorTest {

    private static CompilationUnit parse(String code) {
        return new JavaParser().parse(code).getResult().orElseThrow();
    }

    private static List<ConfigBinding> extract(String code) {
        return ConfigBindingExtractor.extract(parse(code), "Props.java");
    }

    @Test
    void extractsConfigurationPropertiesFieldsWithKebabCase() {
        List<ConfigBinding> bindings = extract("""
            package com.example;
            @ConfigurationProperties(prefix = "jairouter.security.jwt")
            public class JwtProperties {
                private boolean enabled;
                private String tokenHeaderName;
                private static final long serialVersionUID = 1L;

                @Value("${jwt.issuer:https://default}")
                private String issuer;
            }
            """);

        ConfigBinding enabled = bindings.stream()
            .filter(b -> "jairouter.security.jwt.enabled".equals(b.configKey())).findFirst().orElse(null);
        assertNotNull(enabled, "应提取 prefix + kebab(字段名)");
        assertEquals("enabled", enabled.fieldName());
        assertEquals(ConfigBindingExtractor.TYPE_CONFIGURATION_PROPERTIES, enabled.bindingType());
        assertEquals("Props.java", enabled.filePath());
        assertTrue(enabled.startLine() > 0);

        assertTrue(bindings.stream().anyMatch(b -> "jairouter.security.jwt.token-header-name".equals(b.configKey())
            && "tokenHeaderName".equals(b.fieldName())), "驼峰字段名应转换为 kebab-case 配置键");
        assertTrue(bindings.stream().noneMatch(b -> "serialVersionUID".equals(b.fieldName())
            || "serial-version-u-i-d".equals(b.configKey())), "static 字段不是绑定项");

        assertTrue(bindings.stream().anyMatch(b -> "jwt.issuer".equals(b.configKey())
            && "issuer".equals(b.fieldName())
            && ConfigBindingExtractor.TYPE_VALUE.equals(b.bindingType())), "字段 @Value 占位符应生成 Value 绑定");
    }

    @Test
    void extractsRecordComponentsAndEnvironmentReads() {
        List<ConfigBinding> bindings = extract("""
            package com.example;
            @ConfigurationProperties(prefix = "app.retry")
            public record RetryProps(int maxAttempts, long backoffMillis) {}

            class Reader {
                private final Environment env;

                @Value("${app.timeout:3000}")
                private long timeout;

                public String mode() {
                    return env.getProperty("app.mode", "default");
                }
            }
            """);

        assertTrue(bindings.stream().anyMatch(b -> "app.retry.max-attempts".equals(b.configKey())
            && ConfigBindingExtractor.TYPE_CONFIGURATION_PROPERTIES.equals(b.bindingType())), "record 组件应生成绑定");
        assertTrue(bindings.stream().anyMatch(b -> "app.retry.backoff-millis".equals(b.configKey())));
        assertTrue(bindings.stream().anyMatch(b -> "app.timeout".equals(b.configKey())
            && ConfigBindingExtractor.TYPE_VALUE.equals(b.bindingType())));
        ConfigBinding envRead = bindings.stream()
            .filter(b -> "app.mode".equals(b.configKey())
                && ConfigBindingExtractor.TYPE_ENVIRONMENT.equals(b.bindingType()))
            .findFirst().orElse(null);
        assertNotNull(envRead, "Environment.getProperty 字面量应生成读取点");
        assertTrue(envRead.startLine() > 0);
    }

    @Test
    void skipsNonLiteralConfigExpressions() {
        List<ConfigBinding> bindings = extract("""
            package com.example;
            @ConfigurationProperties(prefix = PREFIX_CONST)
            public class DynamicProps {
                private String value;

                @Value("${" + "dynamic.key" + "}")
                private String dynamic;

                public String read(Environment env, String key) {
                    return env.getProperty(key);
                }
            }
            """);

        assertTrue(bindings.stream().noneMatch(b -> "value".equals(b.fieldName())
            && ConfigBindingExtractor.TYPE_CONFIGURATION_PROPERTIES.equals(b.bindingType())), "常量 prefix 无法静态求值，不生成绑定");
        assertTrue(bindings.stream().noneMatch(b -> "dynamic".equals(b.fieldName())), "非字面量 @Value 拼接应跳过");
        assertTrue(bindings.stream().noneMatch(b -> b.fieldName() != null && b.fieldName().equals("key")), "变量键读取不生成绑定");
    }
}
