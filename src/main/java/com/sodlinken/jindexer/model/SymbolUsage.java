package com.sodlinken.jindexer.model;

/**
 * 语法层用法记录（索引格式 4 起写入 symbol_usages 表）。
 * <p>它只记录“源码里出现了一次怎样形态的用法”，不落库解析结果；
 * 目标符号在查询时由 {@code UsageResolver} 按 receiver_type、限定符、参数个数与名字唯一性重算，
 * 这样任何文件变化都不会让其它文件里已解析的目标失效。</p>
 */
public record SymbolUsage(
    long id,
    String refKind,
    String refName,
    String qualifier,
    String receiverType,
    int argCount,
    String fromFile,
    int fromLine,
    String callerSymbol,
    String context
) {
    public static final String CALL = "CALL";
    public static final String METHOD_REF = "METHOD_REF";
    public static final String FIELD_ACCESS = "FIELD_ACCESS";
    public static final String NAME_USE = "NAME_USE";
    public static final String TYPE_USE = "TYPE_USE";
    public static final String ANNOTATION = "ANNOTATION";
    public static final String CTOR = "CTOR";

    /** 该用法是否可能指向方法（而不是字段/类型）。 */
    public boolean isMethodUsage() {
        return CALL.equals(refKind) || METHOD_REF.equals(refKind);
    }

    /** 该用法是否可能指向字段。 */
    public boolean isFieldUsage() {
        return FIELD_ACCESS.equals(refKind) || NAME_USE.equals(refKind);
    }

    /** 该用法是否可能指向类型（类/接口/注解/构造调用）。 */
    public boolean isTypeUsage() {
        return TYPE_USE.equals(refKind) || CTOR.equals(refKind) || ANNOTATION.equals(refKind);
    }
}
