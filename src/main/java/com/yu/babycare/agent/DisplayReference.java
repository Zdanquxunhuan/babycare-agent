package com.yu.babycare.agent;

import com.yu.babycare.catalog.Catalog;

import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 指代解析器：把模型给的“它/第几款/品牌名”等指代词，映射到已展示列表里的具体 SKU。
 * Reference resolver: maps the model's referring wording ("it / the Nth / a brand name") to a
 * concrete SKU in the shown list.
 *
 * <p>分层职责 / Responsibilities:
 * <ul>
 *   <li>{@link #unique()} 在“唯一可判定”时给答案，否则返回 {@code null} / gives an answer only when uniquely determinable</li>
 *   <li>{@link #explicitSingleRequest()} / {@link #ambiguous()} 判定是否属于“明确指单件却无法定位” / decide "clearly one item but unlocatable"</li>
 *   <li>{@link #resolve} 综合原话、序号、品牌与选中态做最终裁决，并用 position 做交叉校验 / fuses wording, ordinal, brand and selection, cross-checking position</li>
 * </ul>
 */
final class DisplayReference {
    private final String question;
    private final LanguageModel.Context context;
    /** 字面序号（如“第2款”“最后一个”），无法判定时为 {@code null} / literal ordinal ("2nd", "the last"); {@code null} when undeterminable. */
    private final Integer ordinal;
    /** 原话里出现的品牌词，用于唯一匹配 / brand words appearing in the question, used for unique matching. */
    private final Set<String> brands;
    /** SKU → 可读行，用于按品牌/名称反查 / SKU → readable row, for reverse lookup by brand/name. */
    private final Map<String,Catalog.Offer> rows;

    /**
     * 构造时解析字面序号与品牌 / Parse the literal ordinal and brands at construction.
     *
     * @param question 原话 / the question
     * @param rows     已展示 SKU 的行 / rows of shown SKUs
     * @param context  上下文 / the context
     * @param plan     本轮解析建议 / this turn's plan
     */
    DisplayReference(String question, Map<String,Catalog.Offer> rows, LanguageModel.Context context, LanguageModel.Plan plan) {
        this.question = question;
        this.context = context;
        this.rows = rows;
        brands = new HashSet<>();
        // 先收集原话里提到的品牌，供后续唯一匹配。 / Collect brands mentioned in the question for later unique matching.
        for (var row : rows.values()) {
            if (question.contains(row.brand())) brands.add(row.brand());
        }
        // Only use a parsed ordinal to disambiguate a correction supported by literal ordinals.
        // 只有当“模型解析的序号”与“字面序号”一致时，才采用该序号，避免模型臆测。 / Only adopt the model's ordinal when it agrees with a literal one, to avoid model guesses.
        var literal = Guide.reference(question, plan.reference(), brands, false);
        var explicit = Guide.reference(question, null, brands, false);
        if (explicit != null && explicit.kind() == LanguageModel.ReferenceKind.POSITION)
            ordinal = literal.position();
        // “最后一个/排后面”等指代末位；列表恰好两款时“排后面”也指末位。 / Phrases like "the last / behind" mean the tail; with exactly two items "behind" also means the tail.
        else if (question.matches(".*(最后|最末)(面)?(那|的|一)?(一个|一款|个|款|件).*")
                || (context.displayedSkus().size()==2 && question.contains("排后面")))
            ordinal = context.displayedSkus().size();
        // “最前面/头一个”指首位。 / Phrases like "the front / first" mean the head.
        else if (question.matches(".*(最前面|头一个|头一款).*")) ordinal = 1;
        else ordinal = null;
    }

    // Guard literal ordinals and bare pronouns. The model chooses the scope of compound utterances.
    // 原话里出现字面序号或裸代词（“它/这款”），视为“明确在指单件”，需谨慎处理。 / A literal ordinal or bare pronoun ("it/this one") counts as clearly pointing at one item and needs care.
    boolean explicitSingleRequest() {
        return ordinal != null || question.strip().matches("(就|要|选|看看)?(它|这款|这个|那个|那款|这一款)(吧|呢|吗)?[。？?!！]?");
    }

    // “明确指单件或含指示词，但无法唯一定位”即为歧义，需要澄清。 / "Clearly points at one item or contains a pointer, yet cannot be uniquely located" means ambiguous; ask to clarify.
    boolean ambiguous() {
        return (explicitSingleRequest() || hasPointer(question)) && unique() == null;
    }

    /** 是否含指示性代词 / Whether the phrase contains a pointing pronoun. */
    private boolean hasPointer(String phrase) {
        return phrase.matches(".*(它|这个|那个|这款|那款|这一款|那一行|刚才选的).*")
            || (context.conditions().selectedSku()!=null && phrase.matches(".*(再查一次|再核实|多少钱|改拿|改买).*"));
    }

    /** 在“能唯一判定”时返回 SKU，否则 {@code null} / Return the SKU when uniquely determinable, else {@code null}. */
    private String unique() {
        var list = context.displayedSkus();
        // 序号优先：落在合法范围内才采用。 / Ordinal first: use it only within a valid range.
        if (ordinal != null)
            return ordinal >= 1 && ordinal <= list.size() ? list.get(ordinal-1) : null;
        // 只匹配到一个品牌对应的款时可用品牌定位。 / A single brand that matches exactly one row can locate it.
        if (brands.size() == 1) {
            var matches = list.stream().filter(sku -> rows.containsKey(sku) && brands.contains(rows.get(sku).brand())).toList();
            return matches.size()==1 ? matches.getFirst() : null;
        }
        // 其次用“已选中且仍在列表里”的款。 / Next, use the selected SKU if it is still in the list.
        String selected = context.conditions().selectedSku();
        if (selected != null && list.contains(selected)) return selected;
        // 最后：列表只剩一款时可默认它。 / Finally, a single-item list defaults to that item.
        return list.size()==1 ? list.getFirst() : null;
    }

    /**
     * 把 verify_item 的参数解析成 SKU / Resolve verify_item arguments to a SKU.
     *
     * <p>规则 / Rules:
     * <ol>
     *   <li>phrase 必须非空且是原话的子串 / phrase must be non-blank and a substring of the question</li>
     *   <li>仅凭尺码/包数不足以选中任意款，必须存在序号/名称/指示词 / a size or pack count alone cannot pick a row; an ordinal/name/pointer must exist</li>
     *   <li>position 只用于交叉校验，必须与真实展示序号一致 / position is only a cross-check and must match the real display ordinal</li>
     * </ol>
     *
     * @param args 工具参数 / tool arguments
     * @return SKU 或 {@code null}（无法解析）/ the SKU or {@code null} when unresolvable
     */
    String resolve(JsonNode args) {
        String phrase = args.path("phrase").asString("");
        if (phrase.isBlank() || !question.contains(phrase)) return null;
        // A size or pack count alone must never select an arbitrary row. The position argument
        // is only a cross-check of a reference independently resolved from the actual display.
        // 按名称/SKU 精确指到某一款时的候选。 / Candidates when the phrase names a specific row by SKU/name.
        var named = rows.values().stream().filter(row -> phrase.contains(row.sku()) || phrase.contains(row.name())).toList();
        if (ordinal == null && named.isEmpty() && !hasPointer(phrase)
                && !(hasPointer(question) && brands.stream().anyMatch(phrase::contains))) return null;
        // 唯一命名行优先，否则退回 unique() 判定。 / A uniquely named row wins; otherwise fall back to unique().
        String sku = named.size()==1 && ordinal==null ? named.getFirst().sku() : unique();
        var pos = args.get("position");
        if (sku == null || !rows.containsKey(sku)) return null;
        // position 若提供，必须与展示顺序严格一致（1-based）。 / If position is given, it must strictly match the 1-based display order.
        if (pos != null && (!pos.isIntegralNumber() || !pos.canConvertToInt()
                || pos.intValue() != context.displayedSkus().indexOf(sku)+1)) return null;
        return sku;
    }
}
