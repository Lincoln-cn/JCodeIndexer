package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.ConfigEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfigFileParserTest {

    private final ConfigFileParser parser = new ConfigFileParser();

    @Test
    void parseYamlFile(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("application.yml");
        Files.writeString(yamlFile, """
            server:
              port: 8080
              host: localhost
            spring:
              datasource:
                url: jdbc:mysql://localhost:3306/mydb
                username: root
            """);

        List<ConfigEntry> entries = parser.parse("application.yml", yamlFile);
        assertEquals(4, entries.size());

        ConfigEntry port = entries.stream()
            .filter(e -> e.key().equals("server.port"))
            .findFirst().orElse(null);
        assertNotNull(port);
        assertEquals("8080", port.value());
        assertEquals(ConfigEntry.ConfigType.YAML, port.configType());
    }

    @Test
    void parseNestedYamlMap(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            level1:
              level2:
                level3:
                  key: deep-value
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        assertEquals(1, entries.size());
        assertEquals("level1.level2.level3.key", entries.get(0).key());
        assertEquals("deep-value", entries.get(0).value());
    }

    @Test
    void parseYamlWithList(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            servers:
              - server1
              - server2
              - server3
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        assertEquals(1, entries.size());
        assertEquals("servers", entries.get(0).key());
        assertTrue(entries.get(0).value().contains("server1"));
    }

    @Test
    void parseYamlWithComments(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            # This is a comment
            server:
              # Another comment
              port: 8080
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        assertEquals(1, entries.size());
        assertEquals("server.port", entries.get(0).key());
    }

    @Test
    void parseYamlWithNullValue(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            server:
              port: 8080
              name:
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        assertEquals(2, entries.size());

        ConfigEntry name = entries.stream()
            .filter(e -> e.key().equals("server.name"))
            .findFirst().orElse(null);
        assertNotNull(name);
        assertNull(name.value());
    }

    @Test
    void parsePropertiesFile(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("app.properties");
        Files.writeString(propsFile, """
            # Database configuration
            db.url=jdbc:mysql://localhost:3306/mydb
            db.username=root
            db.password=secret
            """);

        List<ConfigEntry> entries = parser.parse("app.properties", propsFile);
        assertEquals(3, entries.size());

        ConfigEntry url = entries.stream()
            .filter(e -> e.key().equals("db.url"))
            .findFirst().orElse(null);
        assertNotNull(url);
        assertEquals("jdbc:mysql://localhost:3306/mydb", url.value());
        assertEquals(ConfigEntry.ConfigType.PROPERTIES, url.configType());
    }

    @Test
    void parsePropertiesWithColonSeparator(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("app.properties");
        Files.writeString(propsFile, """
            db.url: jdbc:mysql://localhost:3306/mydb
            db.username: root
            """);

        List<ConfigEntry> entries = parser.parse("app.properties", propsFile);
        assertEquals(2, entries.size());
    }

    @Test
    void parsePropertiesWithPlaceholders(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("app.properties");
        Files.writeString(propsFile, """
            app.name=MyApp
            app.description=The ${app.name} application
            """);

        List<ConfigEntry> entries = parser.parse("app.properties", propsFile);
        assertEquals(2, entries.size());

        ConfigEntry desc = entries.stream()
            .filter(e -> e.key().equals("app.description"))
            .findFirst().orElse(null);
        assertNotNull(desc);
        assertEquals("The ${app.name} application", desc.value());
    }

    @Test
    void parseEnvFile(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
            # Environment variables
            DATABASE_URL=jdbc:mysql://localhost:3306/mydb
            API_KEY=abc123
            """);

        List<ConfigEntry> entries = parser.parse(".env", envFile);
        assertEquals(2, entries.size());

        ConfigEntry dbUrl = entries.stream()
            .filter(e -> e.key().equals("DATABASE_URL"))
            .findFirst().orElse(null);
        assertNotNull(dbUrl);
        assertEquals("jdbc:mysql://localhost:3306/mydb", dbUrl.value());
        assertEquals(ConfigEntry.ConfigType.ENV, dbUrl.configType());
    }

    @Test
    void parseEnvFileWithQuotes(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
            DB_HOST="localhost"
            DB_NAME='mydb'
            """);

        List<ConfigEntry> entries = parser.parse(".env", envFile);
        assertEquals(2, entries.size());

        ConfigEntry host = entries.stream()
            .filter(e -> e.key().equals("DB_HOST"))
            .findFirst().orElse(null);
        assertNotNull(host);
        assertEquals("localhost", host.value());
    }

    @Test
    void parseEnvFileWithEmptyValues(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
            EMPTY_VAR=
            ANOTHER_VAR=value
            """);

        List<ConfigEntry> entries = parser.parse(".env", envFile);
        assertEquals(2, entries.size());
    }

    @Test
    void parseYamlAliasFile(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yaml");
        Files.writeString(yamlFile, """
            database:
              port: 3306
            """);

        List<ConfigEntry> entries = parser.parse("config.yaml", yamlFile);
        assertEquals(1, entries.size());
        assertEquals("database.port", entries.get(0).key());
    }

    @Test
    void findLineNumberYaml(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            # Comment
            server:
              port: 8080
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        assertEquals(1, entries.size());
        // Line 2 is "# Comment", line 3 is "server:", so line number is 3
        assertEquals(3, entries.get(0).line());
    }

    @Test
    void findLineNumberProperties(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("app.properties");
        Files.writeString(propsFile, """
            # Comment
            db.url=jdbc:mysql://localhost
            """);

        List<ConfigEntry> entries = parser.parse("app.properties", propsFile);
        assertEquals(1, entries.size());
        assertEquals(2, entries.get(0).line());
    }

    @Test
    void parseUnsupportedFileType(@TempDir Path tempDir) throws Exception {
        Path xmlFile = tempDir.resolve("config.xml");
        Files.writeString(xmlFile, "<config><key>value</key></config>");

        List<ConfigEntry> entries = parser.parse("config.xml", xmlFile);
        assertTrue(entries.isEmpty());
    }

    @Test
    void isConfigFile() {
        assertTrue(ConfigFileParser.isConfigFile("config.yml"));
        assertTrue(ConfigFileParser.isConfigFile("config.yaml"));
        assertTrue(ConfigFileParser.isConfigFile("app.properties"));
        assertTrue(ConfigFileParser.isConfigFile(".env"));
        assertTrue(ConfigFileParser.isConfigFile("CONFIG.YML"));
        assertFalse(ConfigFileParser.isConfigFile("pom.xml"));
        assertFalse(ConfigFileParser.isConfigFile("build.gradle"));
        assertFalse(ConfigFileParser.isConfigFile("README.md"));
    }

    @Test
    void parseYamlWithMultipleKeys(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            app:
              name: MyApp
              version: 1.0.0
              debug: true
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        assertEquals(3, entries.size());
    }

    @Test
    void parseEmptyPropertiesFile(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("empty.properties");
        Files.writeString(propsFile, "");

        List<ConfigEntry> entries = parser.parse("empty.properties", propsFile);
        assertTrue(entries.isEmpty());
    }

    @Test
    void parseEmptyEnvFile(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, "# Just a comment\n");

        List<ConfigEntry> entries = parser.parse(".env", envFile);
        assertTrue(entries.isEmpty());
    }

    // ---------------------------------------------------------------- issue #8

    @Test
    void yamlLineNumbersFollowEachNestedLeafKey(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("application.yml");
        Files.writeString(yamlFile, """
            spring:
              datasource:
                url: jdbc:mysql://primary/db
              backup:
                url: jdbc:mysql://backup/db
            """);

        List<ConfigEntry> entries = parser.parse("application.yml", yamlFile);
        assertEquals(2, entries.size());
        ConfigEntry primary = entries.stream().filter(e -> e.key().equals("spring.datasource.url")).findFirst().orElseThrow();
        ConfigEntry backup = entries.stream().filter(e -> e.key().equals("spring.backup.url")).findFirst().orElseThrow();
        assertEquals(3, primary.line(), "spring.datasource.url 应在第 3 行");
        assertEquals(5, backup.line(), "同名叶子键 spring.backup.url 应在第 5 行，而不是第一处出现的行");
        assertEquals("jdbc:mysql://backup/db", backup.value());
    }

    @Test
    void yamlLineNumbersForListsAndNulls(@TempDir Path tempDir) throws Exception {
        Path yamlFile = tempDir.resolve("config.yml");
        Files.writeString(yamlFile, """
            servers:
              - node-a
              - node-b
            feature:
              enabled:
            """);

        List<ConfigEntry> entries = parser.parse("config.yml", yamlFile);
        ConfigEntry servers = entries.stream().filter(e -> e.key().equals("servers")).findFirst().orElseThrow();
        ConfigEntry enabled = entries.stream().filter(e -> e.key().equals("feature.enabled")).findFirst().orElseThrow();
        assertEquals(2, servers.line());
        assertEquals(5, enabled.line());
        assertNull(enabled.value());
    }

    @Test
    void propertiesSupportsWhitespaceSeparatorAndTrailingCommentsAreValues(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("app.properties");
        Files.writeString(propsFile, """
            server.port 8080
            app.name\tMy App
            cache.ttl 30 # not a comment in properties
            """);

        List<ConfigEntry> entries = parser.parse("app.properties", propsFile);
        assertEquals(3, entries.size());
        assertEquals("8080", find(entries, "server.port").value());
        assertEquals("My App", find(entries, "app.name").value());
        assertEquals("30 # not a comment in properties", find(entries, "cache.ttl").value());
        assertEquals(1, find(entries, "server.port").line());
        assertEquals(3, find(entries, "cache.ttl").line());
    }

    @Test
    void propertiesSupportsLineContinuationAndEscapes(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("long.properties");
        Files.writeString(propsFile, """
            # comment
            long.value=line1\\
                line2\\
                line3
            escaped.key\\=part=tab\\tend
            unicode=\\u4F60\\u597D
            """);

        List<ConfigEntry> entries = parser.parse("long.properties", propsFile);
        ConfigEntry longValue = find(entries, "long.value");
        assertEquals("line1line2line3", longValue.value(), "续行反斜杠与换行被移除，下一行前导空白被忽略");
        assertEquals(2, longValue.line(), "逻辑行行号取起始物理行");
        assertEquals("tab\tend", find(entries, "escaped.key=part").value());
        assertEquals("你好", find(entries, "unicode").value());
        assertEquals(6, find(entries, "unicode").line());
    }

    @Test
    void propertiesStripsUtf8Bom(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("bom.properties");
        Files.writeString(propsFile, "\uFEFFserver.port=8080\n", java.nio.charset.StandardCharsets.UTF_8);

        List<ConfigEntry> entries = parser.parse("bom.properties", propsFile);
        assertEquals(1, entries.size());
        assertEquals("server.port", entries.get(0).key());
    }

    @Test
    void envSupportsExportPrefixAndInlineComments(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
            export API_URL=https://example.com/path#fragment
            export DB_URL="jdbc:mysql://host/db" # trailing comment
            PLAIN=value # inline comment
            COLOR=#fff
            URL=https://example.com/a#frag
            SINGLE='keep # hash and spaces' # comment
            """);

        List<ConfigEntry> entries = parser.parse(".env", envFile);
        assertEquals("https://example.com/path#fragment", find(entries, "API_URL").value());
        assertEquals("jdbc:mysql://host/db", find(entries, "DB_URL").value());
        assertEquals("value", find(entries, "PLAIN").value());
        assertEquals("#fff", find(entries, "COLOR").value());
        assertEquals("https://example.com/a#frag", find(entries, "URL").value());
        assertEquals("keep # hash and spaces", find(entries, "SINGLE").value());
        assertEquals(1, find(entries, "API_URL").line());
        assertEquals(6, find(entries, "SINGLE").line());
    }

    private static ConfigEntry find(List<ConfigEntry> entries, String key) {
        return entries.stream().filter(e -> e.key().equals(key)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少配置键: " + key + "，实际: " + entries.stream().map(ConfigEntry::key).toList()));
    }
}
