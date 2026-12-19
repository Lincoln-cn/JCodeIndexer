package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Annotation;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 条件装配静态评估单元测试：只对 @ConditionalOnProperty 给出确定结论，其余条件一律 unknown。
 */
class ConditionalBeanEvaluatorTest {

    private static Annotation ann(String name, Map<String, String> attrs) {
        return new Annotation(0, 0, name, attrs);
    }

    @Test
    void recognizesConditionalAnnotations() {
        assertTrue(ConditionalBeanEvaluator.isConditionalAnnotation("ConditionalOnProperty"));
        assertTrue(ConditionalBeanEvaluator.isConditionalAnnotation("ConditionalOnMissingBean"));
        assertTrue(ConditionalBeanEvaluator.isConditionalAnnotation("Conditional"));
        assertTrue(ConditionalBeanEvaluator.isConditionalAnnotation("Profile"));
        assertFalse(ConditionalBeanEvaluator.isConditionalAnnotation("Bean"));
        assertFalse(ConditionalBeanEvaluator.isConditionalAnnotation("ConfigurationProperties"));
        assertFalse(ConditionalBeanEvaluator.isConditionalAnnotation(null));
    }

    @Test
    void onPropertyMatchesWhenValueIsTrue() {
        var a = ann("ConditionalOnProperty", Map.of("prefix", "\"jairouter.security.jwt\"", "name", "\"enabled\""));
        var on = ConditionalBeanEvaluator.evaluate(a, Map.of("jairouter.security.jwt.enabled", "true"));
        assertEquals(ConditionalBeanEvaluator.MATCH, on.evaluation());
        var off = ConditionalBeanEvaluator.evaluate(a, Map.of("jairouter.security.jwt.enabled", "false"));
        assertEquals(ConditionalBeanEvaluator.MISMATCH, off.evaluation());
        assertTrue(off.reason().contains("jairouter.security.jwt.enabled"), "reason 应包含被评估的配置键");
    }

    @Test
    void missingKeyIsUnknownAndMatchIfMissingDoesNotFabricateAValue() {
        var a = ann("ConditionalOnProperty", Map.of("name", "\"custom.enabled\""));
        assertEquals(ConditionalBeanEvaluator.UNKNOWN,
            ConditionalBeanEvaluator.evaluate(a, Map.of("other.key", "x")).evaluation());
        var a2 = ann("ConditionalOnProperty", Map.of("name", "\"custom.enabled\"", "matchIfMissing", "true"));
        var r2 = ConditionalBeanEvaluator.evaluate(a2, Map.of());
        assertEquals(ConditionalBeanEvaluator.UNKNOWN, r2.evaluation(), "属性是否缺失无法从静态假设确认，matchIfMissing 不足以判定存在");
        assertTrue(r2.reason().contains("matchIfMissing"), "unknown 的原因应说明 matchIfMissing 未生效");
    }

    @Test
    void havingValueComparesIgnoringCaseAndRequiresAllNames() {
        var a = ann("ConditionalOnProperty",
            Map.of("name", "{\"a.mode\",\"b.mode\"}", "havingValue", "\"Kafka\""));
        assertEquals(ConditionalBeanEvaluator.MISMATCH,
            ConditionalBeanEvaluator.evaluate(a, Map.of("a.mode", "redis", "b.mode", "kafka")).evaluation());
        assertEquals(ConditionalBeanEvaluator.UNKNOWN,
            ConditionalBeanEvaluator.evaluate(a, Map.of("a.mode", "kafka")).evaluation());
        assertEquals(ConditionalBeanEvaluator.MATCH,
            ConditionalBeanEvaluator.evaluate(a, Map.of("a.mode", "kafka", "b.mode", "KAFKA")).evaluation());
    }

    @Test
    void otherConditionalAnnotationsAreUnknownWithReason() {
        var a = ann("ConditionalOnMissingBean", Map.of("value", "Foo.class"));
        var r = ConditionalBeanEvaluator.evaluate(a, Map.of());
        assertEquals(ConditionalBeanEvaluator.UNKNOWN, r.evaluation());
        assertFalse(r.reason().isBlank(), "unknown 必须说明原因");
    }

    @Test
    void aggregatePrefersMismatchThenUnknown() {
        var match = new ConditionalBeanEvaluator.ConditionEvaluation(ConditionalBeanEvaluator.MATCH, "m");
        var mismatch = new ConditionalBeanEvaluator.ConditionEvaluation(ConditionalBeanEvaluator.MISMATCH, "mis");
        var unknown = new ConditionalBeanEvaluator.ConditionEvaluation(ConditionalBeanEvaluator.UNKNOWN, "u");
        assertEquals(ConditionalBeanEvaluator.MATCH, ConditionalBeanEvaluator.aggregate(List.of(match)));
        assertEquals(ConditionalBeanEvaluator.UNKNOWN, ConditionalBeanEvaluator.aggregate(List.of(match, unknown)));
        assertEquals(ConditionalBeanEvaluator.MISMATCH, ConditionalBeanEvaluator.aggregate(List.of(match, unknown, mismatch)));
        assertEquals(ConditionalBeanEvaluator.UNKNOWN, ConditionalBeanEvaluator.aggregate(List.of()));
    }

    @Test
    void parsesConfigOverrides() {
        Map<String, String> parsed = ConditionalBeanEvaluator.parseConfigOverrides("a.b=true, c.d = FALSE; e.f=\"v\"");
        assertEquals("true", parsed.get("a.b"));
        assertEquals("FALSE", parsed.get("c.d"));
        assertEquals("v", parsed.get("e.f"));
        assertThrows(IllegalArgumentException.class, () -> ConditionalBeanEvaluator.parseConfigOverrides("oops"));
        assertTrue(ConditionalBeanEvaluator.parseConfigOverrides("  ").isEmpty());
        assertTrue(new HashMap<>(parsed).size() == 3);
    }
}
