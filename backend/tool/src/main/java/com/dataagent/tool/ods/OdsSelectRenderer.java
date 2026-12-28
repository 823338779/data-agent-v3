package com.dataagent.tool.ods;

import static com.dataagent.tool.ods.OdsSqlPolicy.unsupported;
import static com.dataagent.tool.ods.StarRocksCatalog.quote;
import static java.util.stream.Collectors.joining;

import com.dataagent.model.ods.OdsPreparedSql;
import java.math.BigDecimal;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.select.*;

/** 两遍走同一棵树。第一遍只收集当前库的实体名，整句合法后才查目录并输出参数化 SQL。 */
final class OdsSelectRenderer {
    private static final Set<String> FUNCTIONS = Set.of("COUNT", "SUM", "MIN", "MAX", "AVG", "ROUND",
            "COALESCE", "NULLIF", "LOWER", "UPPER", "LENGTH", "DATE", "DATE_TRUNC", "ABS", "TRIM", "CONCAT");
    private static final Map<Class<?>, String> OPERATORS = Map.ofEntries(
            Map.entry(EqualsTo.class, "="), Map.entry(NotEqualsTo.class, "<>"), Map.entry(GreaterThan.class, ">"),
            Map.entry(GreaterThanEquals.class, ">="), Map.entry(MinorThan.class, "<"), Map.entry(MinorThanEquals.class, "<="),
            Map.entry(AndExpression.class, "AND"), Map.entry(OrExpression.class, "OR"), Map.entry(Addition.class, "+"),
            Map.entry(Subtraction.class, "-"), Map.entry(Multiplication.class, "*"), Map.entry(Division.class, "/"),
            Map.entry(Modulo.class, "%"));
    private final String schema;
    private final int limit;
    private final Map<String, String> tables = new LinkedHashMap<>();
    private final List<Object> parameters = new ArrayList<>();
    private Set<String> ctes = new HashSet<>();
    private int depth;

    private OdsSelectRenderer(String schema, int limit) {
        this.schema = schema;
        this.limit = limit;
    }

    static OdsPreparedSql render(Select query, String schema, int limit,
            java.util.function.Function<String, String> resolveTable) {
        OdsSelectRenderer renderer = new OdsSelectRenderer(schema, limit);
        renderer.select(query, true);
        renderer.tables.replaceAll((name, ignored) -> resolveTable.apply(name));
        renderer.parameters.clear();
        String sql = renderer.select(query, true);
        return new OdsPreparedSql(sql, List.copyOf(renderer.parameters));
    }

    private String select(Select query, boolean outer) {
        if (query.getForMode() != null || query.getForClause() != null || query.getIsolation() != null
                || query.getFetch() != null || query.getLimitBy() != null || query.getPivot() != null
                || query.getUnPivot() != null || query.isOracleSiblings() || query.isSkipLocked() || query.isNoWait()
                || query.getWait() != null) throw unsupported();
        Set<String> parent = ctes;
        ctes = new HashSet<>(parent);
        StringBuilder sql = new StringBuilder();
        if (query.getWithItemsList() != null) {
            StringJoiner definitions = new StringJoiner(", ", "WITH ", " ");
            for (WithItem<?> item : query.getWithItemsList()) {
                if (item.isRecursive() || item.isMaterialized() || item.getWithItemList() != null
                        || !(item.getParenthesedStatement() instanceof ParenthesedSelect body)) throw unsupported();
                String name = identifier(item.getAliasName());
                definitions.add(quote(name) + " AS " + select(body, false));
                ctes.add(name);
            }
            sql.append(definitions);
        }
        if (query instanceof PlainSelect plain) {
            sql.append(plain(plain));
        } else if (query instanceof SetOperationList set) {
            if (set.getSampleClause() != null) throw unsupported();
            sql.append(select(set.getSelect(0), false));
            for (int i = 0; i < set.getOperations().size(); i++) {
                if (!(set.getOperation(i) instanceof UnionOp union)) throw unsupported();
                sql.append(union.isAll() ? " UNION ALL " : " UNION ").append(select(set.getSelect(i + 1), false));
            }
        } else if (query instanceof ParenthesedSelect nested) {
            sql.append("(").append(select(nested.getSelect(), false)).append(")");
        } else {
            throw unsupported();
        }
        sql.append(order(query.getOrderByElements()));
        sql.append(limit(query, outer));
        ctes = parent;
        return sql.toString();
    }

    private String plain(PlainSelect select) {
        if (select.getIntoTables() != null || select.getIntoTempTable() != null || select.getTop() != null
                || select.getFirst() != null || select.getSkip() != null || select.getOracleHint() != null
                || select.getLateralViews() != null || select.getQualify() != null || select.getWindowDefinitions() != null
                || select.getMySqlSqlCacheFlag() != null || select.getMySqlSqlCalcFoundRows()
                || select.getMySqlHintStraightJoin() || select.isUsingFinal() || select.isUsingOnly()
                || select.getSampleClause() != null || select.getOptimizeFor() != null || select.getForXmlPath() != null
                || select.getKsqlWindow() != null || select.isEmitChanges() || select.getPreferringClause() != null
                || select.getOracleHierarchical() != null || select.getBigQuerySelectQualifier() != null) throw unsupported();
        StringBuilder sql = new StringBuilder("SELECT ");
        Distinct distinct = select.getDistinct();
        if (distinct != null) {
            if (distinct.getOnSelectItems() != null || distinct.isUseUnique()) throw unsupported();
            sql.append("DISTINCT ");
        }
        sql.append(select.getSelectItems().stream().map(item -> expression(item.getExpression()) + alias(item.getAlias()))
                .collect(joining(", ")));
        if (select.getFromItem() != null) sql.append(" FROM ").append(from(select.getFromItem()));
        if (select.getJoins() != null) for (Join join : select.getJoins()) sql.append(join(join));
        if (select.getWhere() != null) sql.append(" WHERE ").append(expression(select.getWhere()));
        GroupByElement group = select.getGroupBy();
        if (group != null) {
            if (group.isMysqlWithRollup() || !group.getGroupingSets().isEmpty()) throw unsupported();
            sql.append(" GROUP BY ").append(expressions(group.getGroupByExpressionList()));
        }
        if (select.getHaving() != null) sql.append(" HAVING ").append(expression(select.getHaving()));
        return sql.toString();
    }

    private String from(FromItem item) {
        if (item instanceof ParenthesedSelect subquery && !(item instanceof LateralSubSelect)) {
            return select(subquery, false) + alias(item.getAlias());
        }
        if (!(item instanceof Table table) || table.getPivot() != null || table.getUnPivot() != null
                || table.getIndexHint() != null || table.getSqlServerHints() != null || table.getSampleClause() != null) {
            throw unsupported();
        }
        String name = tableName(table);
        if (table.getSchemaName() == null && ctes.contains(name)) return quote(name) + alias(table.getAlias());
        tables.putIfAbsent(name, name);
        return quote(schema) + "." + quote(tables.get(name)) + alias(table.getAlias());
    }

    private String tableName(Table table) {
        if (table.getNameParts().size() > 3
                || table.getNameParts().size() > 1 && !schema.equals(identifier(table.getSchemaName()))
                || table.getNameParts().size() == 3 && !"default_catalog".equals(identifier(table.getDatabaseName()))) {
            throw new OdsException("ODS_SCHEMA_DENIED", "只能查询会话选择的 ODS schema");
        }
        return identifier(table.getName());
    }

    private String alias(Alias alias) {
        if (alias == null) return "";
        if (alias.getAliasColumns() != null) throw unsupported();
        return " AS " + quote(identifier(alias.getName()));
    }

    private String identifier(String value) {
        if (value == null) throw unsupported();
        if (value.startsWith("`") && value.endsWith("`") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        if (!value.matches("[\\p{L}\\p{N}_ -]+") || value.isBlank()) throw unsupported();
        return value;
    }

    private String join(Join join) {
        if (join.isApply() || join.isSemi() || join.isStraight() || join.isGlobal() || join.isNatural()
                || join.getJoinHint() != null || join.getJoinWindow() != null) throw unsupported();
        String type = join.isSimple() ? ", " : join.isLeft() ? " LEFT JOIN " : join.isRight() ? " RIGHT JOIN "
                : join.isFull() ? " FULL JOIN " : join.isCross() ? " CROSS JOIN " : " JOIN ";
        String sql = type + from(join.getRightItem());
        if (!join.getOnExpressions().isEmpty()) {
            sql += " ON " + join.getOnExpressions().stream().map(this::expression).collect(joining(" AND "));
        }
        if (join.getUsingColumns() != null && !join.getUsingColumns().isEmpty()) {
            sql += " USING (" + expressions(join.getUsingColumns()) + ")";
        }
        return sql;
    }

    private String order(List<OrderByElement> items) {
        if (items == null || items.isEmpty()) return "";
        StringJoiner order = new StringJoiner(", ", " ORDER BY ", "");
        for (OrderByElement item : items) {
            if (item.getNullOrdering() != null || item.isMysqlWithRollup()) throw unsupported();
            String direction = item.isAscDescPresent() ? (item.isAsc() ? " ASC" : " DESC") : "";
            order.add(expression(item.getExpression()) + direction);
        }
        return order.toString();
    }

    private String limit(Select query, boolean outer) {
        Limit limitClause = query.getLimit();
        Offset offsetClause = query.getOffset();
        long rows = outer ? limit + 1L : Long.MAX_VALUE;
        Expression offset = offsetClause == null ? null : offsetClause.getOffset();
        if (limitClause != null) {
            if (limitClause.getByExpressions() != null) throw unsupported();
            rows = Math.min(rows, count(limitClause.getRowCount()));
            if (limitClause.getOffset() != null) {
                if (offset != null) throw unsupported();
                offset = limitClause.getOffset();
            }
        }
        String sql = outer || limitClause != null ? " LIMIT " + rows : "";
        if (offset != null) sql += " OFFSET " + count(offset);
        return sql;
    }

    private long count(Expression expression) {
        if (!(expression instanceof LongValue value) || value.getBigIntegerValue().bitLength() > 63
                || value.getValue() < 0) throw unsupported();
        return value.getValue();
    }

    private String expressions(List<? extends Expression> items) {
        return items.stream().map(this::expression).collect(joining(", "));
    }

    private String expression(Expression item) {
        if (++depth > 128) throw unsupported();
        String rendered = renderExpression(item);
        depth--;
        return rendered;
    }

    private String renderExpression(Expression item) {
        if (item instanceof Column column) {
            if (column.getArrayConstructor() != null) throw unsupported();
            String prefix = column.getTable() == null ? "" : quote(tableName(column.getTable())) + ".";
            return prefix + quote(identifier(column.getColumnName()));
        }
        if (item instanceof AllColumns all) {
            if (all.getExceptColumns() != null || all.getReplaceExpressions() != null) throw unsupported();
            return all instanceof AllTableColumns qualified ? quote(tableName(qualified.getTable())) + ".*" : "*";
        }
        if (item instanceof NullValue) return "NULL";
        if (item instanceof StringValue value && value.getPrefix() == null) return bind(value.getNotExcapedValue());
        if (item instanceof LongValue value) return bind(value.getBigIntegerValue());
        if (item instanceof DoubleValue value) return bind(new BigDecimal(value.toString()));
        if (item instanceof BooleanValue value) return bind(value.getValue());
        if (item instanceof ParenthesedSelect select) return select(select, false);
        if (item instanceof ParenthesedExpressionList<?> list) return "(" + expressions(list) + ")";
        if (item instanceof Function function) return function(function);
        if (item instanceof AnalyticExpression window) return window(window);
        if (item instanceof CastExpression cast) return cast(cast);
        if (item instanceof CaseExpression choice) return choice(choice);
        if (item instanceof SignedExpression signed && (signed.getSign() == '-' || signed.getSign() == '+')) {
            return "(" + signed.getSign() + expression(signed.getExpression()) + ")";
        }
        if (item instanceof NotExpression not) return "(NOT " + expression(not.getExpression()) + ")";
        if (item instanceof ExistsExpression exists) {
            return (exists.isNot() ? "NOT EXISTS " : "EXISTS ") + expression(exists.getRightExpression());
        }
        if (item instanceof IsNullExpression check) {
            return "(" + expression(check.getLeftExpression()) + (check.isNot() ? " IS NOT NULL)" : " IS NULL)");
        }
        if (item instanceof Between between) {
            return "(" + expression(between.getLeftExpression()) + (between.isNot() ? " NOT BETWEEN " : " BETWEEN ")
                    + expression(between.getBetweenExpressionStart()) + " AND " + expression(between.getBetweenExpressionEnd()) + ")";
        }
        if (item instanceof InExpression in && !in.isGlobal()) {
            return "(" + expression(in.getLeftExpression()) + (in.isNot() ? " NOT IN " : " IN ")
                    + expression(in.getRightExpression()) + ")";
        }
        if (item instanceof LikeExpression like && like.getEscape() == null
                && like.getLikeKeyWord() == LikeExpression.KeyWord.LIKE) {
            return "(" + expression(like.getLeftExpression()) + (like.isNot() ? " NOT LIKE " : " LIKE ")
                    + expression(like.getRightExpression()) + ")";
        }
        if (item instanceof BinaryExpression binary && OPERATORS.containsKey(item.getClass())) {
            return "(" + expression(binary.getLeftExpression()) + " " + OPERATORS.get(item.getClass()) + " "
                    + expression(binary.getRightExpression()) + ")";
        }
        throw unsupported();
    }

    private String bind(Object value) {
        parameters.add(value);
        return "?";
    }

    private String function(Function function) {
        String name = function.getName().toUpperCase(Locale.ROOT);
        if (!FUNCTIONS.contains(name) || function.getMultipartName().size() != 1 || function.getNamedParameters() != null
                || function.getKeep() != null || function.getAttribute() != null || function.getOrderByElements() != null
                || function.getLimit() != null || function.getHavingClause() != null || function.getExtraKeyword() != null
                || function.getNullHandling() != null || function.isUnique() || function.isEscaped()
                || function.getParameters() == null) throw unsupported();
        return name + "(" + (function.isDistinct() ? "DISTINCT " : "") + expressions(function.getParameters()) + ")";
    }

    private String window(AnalyticExpression window) {
        String name = window.getName().toUpperCase(Locale.ROOT);
        if (!Set.of("RANK", "ROW_NUMBER", "SUM", "COUNT", "MIN", "MAX", "AVG").contains(name)
                || window.getType() != AnalyticType.OVER || window.getFilterExpression() != null
                || window.getWindowElement() != null || window.getWindowName() != null || window.getKeep() != null
                || window.getOffset() != null || window.getDefaultValue() != null || window.isDistinct()
                || window.getFuncOrderBy() != null || window.getNullHandling() != null) throw unsupported();
        String value = window.isAllColumns() ? "*" : window.getExpression() == null ? "" : expression(window.getExpression());
        String partition = window.getPartitionExpressionList() == null ? ""
                : "PARTITION BY " + expressions(window.getPartitionExpressionList());
        return name + "(" + value + ") OVER (" + partition + order(window.getOrderByElements()) + ")";
    }

    private String choice(CaseExpression choice) {
        StringBuilder sql = new StringBuilder("CASE");
        if (choice.getSwitchExpression() != null) sql.append(" ").append(expression(choice.getSwitchExpression()));
        for (WhenClause clause : choice.getWhenClauses()) {
            sql.append(" WHEN ").append(expression(clause.getWhenExpression()))
                    .append(" THEN ").append(expression(clause.getThenExpression()));
        }
        if (choice.getElseExpression() != null) sql.append(" ELSE ").append(expression(choice.getElseExpression()));
        return sql.append(" END").toString();
    }

    private String cast(CastExpression cast) {
        ColDataType type = cast.getColDataType();
        if (type == null || cast.getFormat() != null || type.getCharacterSet() != null || type.getArrayData() != null
                && !type.getArrayData().isEmpty()) throw unsupported();
        String target = type.getDataType().toUpperCase(Locale.ROOT).replace(" ", "");
        List<String> args = type.getArgumentsStringList();
        if (args != null) {
            if (args.size() > 2 || args.stream().anyMatch(arg -> !arg.matches("[0-9]{1,6}"))) throw unsupported();
            target += "(" + String.join(", ", args) + ")";
        }
        if (!Set.of("INT", "BIGINT", "DOUBLE", "DECIMAL", "VARCHAR", "STRING", "DATE", "DATETIME", "BOOLEAN")
                .contains(target) && !target.matches("DECIMAL\\([0-9]{1,2}(, ?[0-9]{1,2})?\\)|VARCHAR\\([0-9]{1,6}\\)")) {
            throw unsupported();
        }
        return "CAST(" + expression(cast.getLeftExpression()) + " AS " + target + ")";
    }
}
