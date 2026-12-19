package com.sodlinken.jindexer.parser;

import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.TypeParameter;
import com.sodlinken.jindexer.model.SymbolUsage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 索引格式 4：用 JavaParser AST 提取语法层用法（symbol_usages）。
 * <p>只做“本文件内可确定的轻量推断”（局部变量/参数/字段的声明类型、this/super、显式类名），
 * 不做跨文件符号解析；跨文件目标由查询时的 {@code UsageResolver} 计算。</p>
 * <p>注释、字符串、Javadoc、import、package 与声明名都不会被当作使用。</p>
 */
public final class SymbolUsageExtractor {

    private static final int MAX_CONTEXT = 300;
    private static final int MAX_QUALIFIER = 200;

    /** 与既有类型引用提取保持一致的 JDK 常见类型过滤，避免制造大量无意义的 unresolved。 */
    private static final Set<String> COMMON_TYPES = Set.of(
        "String", "Object", "Integer", "Long", "Boolean", "Double", "Float", "List", "Map", "Set",
        "Void", "Byte", "Short", "Character", "Number", "CharSequence", "Comparable", "Iterable",
        "Iterator", "Exception", "RuntimeException", "Throwable", "Error", "Optional", "Stream",
        "Collection", "Collections", "Arrays", "Class", "Enum", "Record"
    );

    private static final Set<String> PRIMITIVES = Set.of(
        "int", "long", "short", "byte", "char", "boolean", "float", "double", "void", "var"
    );

    private SymbolUsageExtractor() {
    }

    /**
     * 从已解析的编译单元提取用法。返回结果按 fromLine/refKind/refName 排序，保证入库顺序确定。
     */
    public static List<SymbolUsage> extract(CompilationUnit cu, String relativePath, String[] lines) {
        if (cu == null) return List.of();
        Ctx ctx = new Ctx(cu, relativePath, lines);
        List<SymbolUsage> out = new ArrayList<>();

        // CALL
        for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
            Optional<Expression> scope = call.getScope();
            String qualifier = scope.map(s -> trunc(s.toString(), MAX_QUALIFIER)).orElse(null);
            String receiver = scope.map(s -> ctx.inferReceiverType(s, call)).orElse(null);
            if (receiver == null && scope.isPresent() && scope.get() instanceof ThisExpr) {
                receiver = ctx.enclosingTypeQn(call);
            }
            out.add(ctx.usage(SymbolUsage.CALL, call.getNameAsString(), qualifier, receiver,
                call.getArguments().size(), call));
        }

        // METHOD_REF（Foo::bar 是 Reactor/Stream 回调里最常见的“看似没人调用”的入口）
        for (MethodReferenceExpr ref : cu.findAll(MethodReferenceExpr.class)) {
            Expression scope = ref.getScope();
            String qualifier = trunc(scope.toString(), MAX_QUALIFIER);
            if ("new".equals(ref.getIdentifier())) {
                String typeName = simpleTypeName(scope.toString());
                if (typeName != null) {
                    out.add(ctx.usage(SymbolUsage.CTOR, typeName, qualifier, null, -1, ref));
                }
                continue;
            }
            String receiver = ctx.inferReceiverType(scope, ref);
            out.add(ctx.usage(SymbolUsage.METHOD_REF, ref.getIdentifier(), qualifier, receiver, -1, ref));
        }

        // FIELD_ACCESS
        for (FieldAccessExpr fa : cu.findAll(FieldAccessExpr.class)) {
            Expression scope = fa.getScope();
            String qualifier = trunc(scope.toString(), MAX_QUALIFIER);
            String receiver = ctx.inferReceiverType(scope, fa);
            out.add(ctx.usage(SymbolUsage.FIELD_ACCESS, fa.getNameAsString(), qualifier, receiver, -1, fa));
        }

        // CTOR（new X(...)）
        for (ObjectCreationExpr oce : cu.findAll(ObjectCreationExpr.class)) {
            String typeName = oce.getType().getNameAsString();
            String qualifier = trunc(oce.getType().getNameWithScope(), MAX_QUALIFIER);
            out.add(ctx.usage(SymbolUsage.CTOR, typeName, qualifier, null, oce.getArguments().size(), oce));
        }

        // TYPE_USE（声明类型、泛型参数、强转、instanceof、类字面量等）
        for (ClassOrInterfaceType type : cu.findAll(ClassOrInterfaceType.class)) {
            if (isPartOfCreationType(type)) continue;
            String name = type.getNameAsString();
            if (COMMON_TYPES.contains(name) || PRIMITIVES.contains(name)) continue;
            if (ctx.isTypeParameterInScope(name, type)) continue;
            String withScope = type.getNameWithScope();
            String qualifier = withScope.contains(".") ? trunc(withScope, MAX_QUALIFIER) : null;
            out.add(ctx.usage(SymbolUsage.TYPE_USE, name, qualifier, null, -1, type));
        }

        // ANNOTATION
        for (AnnotationExpr ann : cu.findAll(AnnotationExpr.class)) {
            String full = ann.getNameAsString();
            String simple = full.contains(".") ? full.substring(full.lastIndexOf('.') + 1) : full;
            String qualifier = full.contains(".") ? trunc(full, MAX_QUALIFIER) : null;
            out.add(ctx.usage(SymbolUsage.ANNOTATION, simple, qualifier, null, -1, ann));
        }

        // NAME_USE（无限定标识符；跳过局部变量、参数与接收者位置，避免把变量名当字段用）
        for (NameExpr ne : cu.findAll(NameExpr.class)) {
            if (isNonUsageName(ne)) continue;
            String name = ne.getNameAsString();
            if (name.isEmpty()) continue;
            if (ctx.lookupLocal(name, ne) != null) continue;
            out.add(ctx.usage(SymbolUsage.NAME_USE, name, null, null, -1, ne));
        }

        out.sort(Comparator.comparingInt(SymbolUsage::fromLine)
            .thenComparing(SymbolUsage::refKind)
            .thenComparing(SymbolUsage::refName)
            .thenComparing(u -> u.qualifier() == null ? "" : u.qualifier()));
        return out;
    }

    private static boolean isNonUsageName(NameExpr ne) {
        Node parent = ne.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call && call.getScope().orElse(null) == ne) return true;
        if (parent instanceof FieldAccessExpr fa && fa.getScope() == ne) return true;
        if (parent instanceof MethodReferenceExpr mr && mr.getScope() == ne) return true;
        if (parent instanceof SwitchEntry) return true;
        return false;
    }

    /** 类型链（Outer.Inner）整体属于 new 表达式的创建类型时跳过，由 CTOR 记录代表。 */
    private static boolean isPartOfCreationType(ClassOrInterfaceType type) {
        Node cur = type;
        while (cur != null) {
            Node parent = cur.getParentNode().orElse(null);
            if (parent instanceof ClassOrInterfaceType) {
                cur = parent;
                continue;
            }
            return parent instanceof ObjectCreationExpr;
        }
        return false;
    }

    private static String simpleTypeName(String text) {
        String s = normalizeTypeName(text);
        return s;
    }

    public static String normalizeTypeName(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        int lt = s.indexOf('<');
        if (lt >= 0) s = s.substring(0, lt);
        s = s.replace("[]", "").replace("...", "").trim();
        int dot = s.lastIndexOf('.');
        if (dot >= 0) s = s.substring(dot + 1);
        int dollar = s.lastIndexOf('$');
        if (dollar >= 0) s = s.substring(dollar + 1);
        if (s.isEmpty() || PRIMITIVES.contains(s)) return null;
        return s;
    }

    private static String trunc(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static int posKey(Node n) {
        Optional<Position> p = n.getBegin();
        return p.map(position -> position.line * 1_000_000 + position.column).orElse(Integer.MAX_VALUE);
    }

    private static final class Ctx {
        private final CompilationUnit cu;
        private final String relativePath;
        private final String[] lines;
        private final String packageName;

        Ctx(CompilationUnit cu, String relativePath, String[] lines) {
            this.cu = cu;
            this.relativePath = relativePath;
            this.lines = lines;
            this.packageName = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        }

        SymbolUsage usage(String kind, String name, String qualifier, String receiverType, int argCount, Node at) {
            int line = at.getBegin().map(p -> p.line).orElse(0);
            return new SymbolUsage(0, kind, name, qualifier, receiverType, argCount,
                relativePath, line, callerSymbol(at), context(line));
        }

        private String context(int line) {
            if (lines == null || line <= 0 || line > lines.length) return "";
            String text = lines[line - 1];
            if (text == null) return "";
            text = text.replace("\r", "").trim();
            return trunc(text, MAX_CONTEXT);
        }

        // ==================== caller ====================

        String callerSymbol(Node at) {
            Node cur = at;
            while (cur != null) {
                if (cur instanceof MethodDeclaration md) {
                    String owner = enclosingTypeQn(md);
                    return owner == null ? md.getNameAsString() : owner + "." + md.getNameAsString();
                }
                if (cur instanceof ConstructorDeclaration cd) {
                    String owner = enclosingTypeQn(cd);
                    return owner == null ? cd.getNameAsString() : owner + "." + cd.getNameAsString();
                }
                if (cur instanceof CompactConstructorDeclaration ccd) {
                    String owner = enclosingTypeQn(ccd);
                    return owner == null ? "<init>" : owner + ".<init>";
                }
                cur = cur.getParentNode().orElse(null);
            }
            String owner = enclosingTypeQn(at);
            return owner == null ? null : owner + ".<init>";
        }

        String enclosingTypeQn(Node at) {
            Node cur = at;
            while (cur != null) {
                if (cur instanceof TypeDeclaration<?> td) {
                    String simple = td.getNameAsString();
                    return packageName.isEmpty() ? simple : packageName + "." + simple;
                }
                cur = cur.getParentNode().orElse(null);
            }
            return null;
        }

        /** 最近的包含方法的拥有者类型（不需要包名，只用于比较父子类型）。 */
        private TypeDeclaration<?> enclosingType(Node at) {
            Node cur = at;
            while (cur != null) {
                if (cur instanceof TypeDeclaration<?> td) return td;
                cur = cur.getParentNode().orElse(null);
            }
            return null;
        }

        // ==================== receiver type inference ====================

        String inferReceiverType(Expression scope, Node at) {
            if (scope == null) return null;
            if (scope instanceof ThisExpr) {
                return enclosingTypeQn(at);
            }
            if (scope instanceof SuperExpr) {
                TypeDeclaration<?> td = enclosingType(at);
                if (td instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration cid && !cid.getExtendedTypes().isEmpty()) {
                    return normalizeTypeName(cid.getExtendedTypes().get(0).getNameAsString());
                }
                return null;
            }
            if (scope instanceof EnclosedExpr en) {
                return inferReceiverType(en.getInner(), at);
            }
            if (scope instanceof CastExpr ce) {
                return normalizeTypeName(ce.getTypeAsString());
            }
            if (scope instanceof ObjectCreationExpr oce) {
                return normalizeTypeName(oce.getType().getNameAsString());
            }
            if (scope instanceof TypeExpr te) {
                return normalizeTypeName(te.getTypeAsString());
            }
            if (scope instanceof NameExpr ne) {
                String name = ne.getNameAsString();
                String localType = lookupLocal(name, at);
                if (localType != null) return normalizeTypeName(localType);
                String fieldType = lookupField(name, at);
                if (fieldType != null) return normalizeTypeName(fieldType);
                // 静态调用/引用：Foo.bar()、Foo::baz、Foo.CONST
                if (!name.isEmpty() && Character.isUpperCase(name.charAt(0))) return normalizeTypeName(name);
                return null;
            }
            if (scope instanceof FieldAccessExpr fa) {
                // this.helper.foo() / Helper.INSTANCE.foo()：this.helper 可取字段声明类型
                if (fa.getScope() instanceof ThisExpr) {
                    String t = lookupField(fa.getNameAsString(), at);
                    return normalizeTypeName(t);
                }
                return null;
            }
            if (scope instanceof ArrayAccessExpr aa) {
                String elem = inferReceiverType(aa.getName(), at);
                return elem;
            }
            return null;
        }

        String lookupLocal(String name, Node at) {
            int atPos = posKey(at);
            Node cur = at;
            while (cur != null) {
                if (cur instanceof MethodDeclaration md) {
                    for (Parameter p : md.getParameters()) {
                        if (p.getNameAsString().equals(name)) return p.getTypeAsString();
                    }
                } else if (cur instanceof ConstructorDeclaration cd) {
                    for (Parameter p : cd.getParameters()) {
                        if (p.getNameAsString().equals(name)) return p.getTypeAsString();
                    }
                } else if (cur instanceof CompactConstructorDeclaration) {
                    Node n = cur;
                    while (n != null && !(n instanceof RecordDeclaration)) n = n.getParentNode().orElse(null);
                    if (n instanceof RecordDeclaration rd) {
                        for (Parameter p : rd.getParameters()) {
                            if (p.getNameAsString().equals(name)) return p.getTypeAsString();
                        }
                    }
                } else if (cur instanceof LambdaExpr le) {
                    for (Parameter p : le.getParameters()) {
                        if (p.getNameAsString().equals(name)) return p.getTypeAsString();
                    }
                } else if (cur instanceof CatchClause cc) {
                    if (cc.getParameter().getNameAsString().equals(name)) return cc.getParameter().getTypeAsString();
                } else if (cur instanceof ForEachStmt fe) {
                    VariableDeclarator v = fe.getVariableDeclarator();
                    if (v.getNameAsString().equals(name)) return v.getTypeAsString();
                } else if (cur instanceof ForStmt fs) {
                    for (Expression init : fs.getInitialization()) {
                        if (init instanceof VariableDeclarationExpr vde) {
                            for (VariableDeclarator v : vde.getVariables()) {
                                if (v.getNameAsString().equals(name)) return v.getTypeAsString();
                            }
                        }
                    }
                } else if (cur instanceof TryStmt ts) {
                    for (Expression res : ts.getResources()) {
                        if (res instanceof VariableDeclarationExpr vde) {
                            for (VariableDeclarator v : vde.getVariables()) {
                                if (v.getNameAsString().equals(name)) return v.getTypeAsString();
                            }
                        }
                    }
                } else if (cur instanceof BlockStmt block) {
                    String found = lookupInStatements(block.getStatements(), name, atPos);
                    if (found != null) return found;
                } else if (cur instanceof SwitchEntry entry) {
                    String found = lookupInStatements(entry.getStatements(), name, atPos);
                    if (found != null) return found;
                }
                cur = cur.getParentNode().orElse(null);
            }
            return null;
        }

        private String lookupInStatements(List<Statement> statements, String name, int atPos) {
            for (Statement st : statements) {
                if (posKey(st) >= atPos) continue;
                if (st instanceof ExpressionStmt es && es.getExpression() instanceof VariableDeclarationExpr vde) {
                    for (VariableDeclarator v : vde.getVariables()) {
                        if (v.getNameAsString().equals(name)) return v.getTypeAsString();
                    }
                }
            }
            return null;
        }

        String lookupField(String name, Node at) {
            Node cur = at;
            while (cur != null) {
                if (cur instanceof TypeDeclaration<?> td) {
                    if (td instanceof RecordDeclaration rd) {
                        for (Parameter p : rd.getParameters()) {
                            if (p.getNameAsString().equals(name)) return p.getTypeAsString();
                        }
                    }
                    for (FieldDeclaration fd : td.getFields()) {
                        for (VariableDeclarator v : fd.getVariables()) {
                            if (v.getNameAsString().equals(name)) return v.getTypeAsString();
                        }
                    }
                }
                cur = cur.getParentNode().orElse(null);
            }
            return null;
        }

        boolean isTypeParameterInScope(String name, Node at) {
            Node cur = at;
            while (cur != null) {
                List<TypeParameter> params = null;
                if (cur instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration cid) params = cid.getTypeParameters();
                else if (cur instanceof RecordDeclaration rd) params = rd.getTypeParameters();
                else if (cur instanceof MethodDeclaration md) params = md.getTypeParameters();
                else if (cur instanceof ConstructorDeclaration cd) params = cd.getTypeParameters();
                if (params != null) {
                    for (TypeParameter tp : params) {
                        if (tp.getNameAsString().equals(name)) return true;
                    }
                }
                cur = cur.getParentNode().orElse(null);
            }
            return false;
        }
    }
}
