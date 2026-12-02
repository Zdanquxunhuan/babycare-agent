package com.yu.babycare.agent;

import com.yu.babycare.auth.StoreSecurity;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.Catalog;
import com.yu.babycare.catalog.StoreStockMode;
import com.yu.babycare.catalog.Catalog.Filter;
import com.yu.babycare.knowledge.Knowledge;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 导购 Agent 的核心决策入口 / Core decision entry point of the guide agent.
 *
 * <p>一次 {@link #answer} 调用把一个自然语言问题变成一条 {@link Reply}，同时给出可跨轮继承的
 * {@link Filter}：先做安全与权限兜底，再让模型把问题解析成结构化计划，最后交给商品目录或
 * {@link PurchasePlanner} 完成检索、价格与库存核验。
 * A single {@link #answer} call turns a natural-language question into a {@link Reply} plus a
 * {@link Filter} that the next turn can inherit: safety and permission guards run first, the
 * model maps the question to a structured plan, and catalog lookup or {@link PurchasePlanner}
 * finally performs retrieval, price and stock verification.
 *
 * <p>设计约束 / Design constraints:
 * <ul>
 *   <li>模型只负责理解与选择，不产出生事实：商品、价格、引用都来自目录、知识库与核验工具。
 *       The model only interprets and selects; product facts, prices and citations always come
 *       from the catalog, knowledge base and verification tools.</li>
 *   <li>任何“条件还不够”的追问也会返回已合并的 {@link Filter}，下一轮可直接继承。
 *       Every clarifying question returns the merged {@link Filter} so the next turn inherits
 *       the partial conditions instead of starting over.</li>
 *   <li>模型不可用或输出无效时返回 503 或降级话术，绝不编造答案。
 *       Model failure or invalid output degrades to 503 or a fallback message; answers are never
 *       fabricated.</li>
 * </ul>
 */
@Service
public class Guide {
    /** 匹配“第 N 款/件/个”这类序号指代，支持阿拉伯数字与中文数字 / Matches ordinal references like "the Nth item", digits or Chinese numerals. */
    private static final Pattern POSITION = Pattern.compile("第\\s*([0-9０-９零一二两三四五六七八九十百]+)\\s*[款件个]");
    /** 匹配“共 N 元”这类合计金额表述，用于判断是否在问总价 / Matches "a total of N yuan", used to detect total-price intent. */
    private static final Pattern COMBINED_AMOUNT = Pattern.compile("共\\s*[0-9]+(?:\\.[0-9]+)?\\s*(?:元|块)");

    /**
     * 售后复核草稿 / After-sales review draft.
     *
     * <p>当用户确认要提交售后时，把它交回前端生成复核单；本类只承载数据，不做业务判断。
     * When the user confirms an after-sales submission, this is returned to the frontend to build
     * a review ticket; it is pure data with no business logic here.
     *
     * @param sourceMessage    触发草稿的原消息 id / the message id that triggered the draft
     * @param sku              复核的商品 SKU / the SKU under review
     * @param name             商品名 / product name
     * @param originalQuestion 原始问题 / the original question
     * @param request          顾客的售后诉求 / the customer's after-sales request
     * @param quantity         数量 / quantity
     * @param quotedTotal      报价合计 / quoted total amount
     */
    public record ReviewDraft(UUID sourceMessage,String sku,String name,String originalQuestion,
                              String request,Integer quantity,BigDecimal quotedTotal) {}

    /**
     * 一轮回答 / One answer returned to the caller.
     *
     * <p>{@code type} 是机器可读的结果码，前端与验收测试据此分支：{@code products}（商品列表）、
     * {@code knowledge}（资料引用）、{@code clarify}（追问）、{@code safety}（就医提示）、
     * {@code empty}（无匹配）、{@code no_evidence}（资料不足）、{@code access_denied}（越权门店）、
     * {@code stock_unavailable}（库存不可用）等；{@code text} 是展示给导购的话术。
     * {@code type} is the machine-readable outcome code consumed by the UI and acceptance tests
     * ({@code products}, {@code knowledge}, {@code clarify}, {@code safety}, {@code empty},
     * {@code no_evidence}, {@code access_denied}, {@code stock_unavailable}, ...);
     * {@code text} is the human-readable message shown to the guide.
     *
     * @param type      结果码 / outcome code
     * @param text      展示话术 / message shown to the user
     * @param products  命中的商品，可能为空 / matched offers, possibly empty
     * @param citations 引用的已审核资料，仅知识类回答有值 / cited approved sources, only for knowledge answers
     * @param quantity  每款商品购买的包数，仅购买规划结果有值 / packs per SKU, set only by purchase planning
     * @param totals    SKU → 合计金额，仅购买规划结果有值 / SKU → total amount, set only by purchase planning
     * @param trace     规划步骤日志，便于排查 / planning step log for troubleshooting
     * @param quotes    SKU → 单包报价明细，核验后附带 / SKU → per-pack quote detail, attached after verification
     * @param policyText 命中的售后条款原文，仅售后政策回答有值 / the matched policy clause text, only for policy answers
     * @param reviewDraft 售后复核草稿，仅复核确认时非空 / the after-sales review draft, non-null only on review confirmation
     * @param basketQuote 多款混搭的整套报价，仅混搭场景有值 / the basket quote for mixed purchases, set only in mixed scenarios
     */
    public record Reply(String type, String text, List<Catalog.Offer> products, List<Knowledge.Evidence> citations,
                        Integer quantity, Map<String,BigDecimal> totals, List<String> trace,
                        Map<String,PurchasePlanner.Quote> quotes, String policyText, ReviewDraft reviewDraft,
                        MixedPurchasePlanner.BasketQuote basketQuote) {
        public Reply(String type, String text, List<Catalog.Offer> products, List<Knowledge.Evidence> citations,
                     Integer quantity, Map<String,BigDecimal> totals, List<String> trace,
                     Map<String,PurchasePlanner.Quote> quotes, String policyText, ReviewDraft reviewDraft) {
            this(type,text,products,citations,quantity,totals,trace,quotes,policyText,reviewDraft,null);
        }
        public Reply(String type, String text, List<Catalog.Offer> products, List<Knowledge.Evidence> citations,
                     Integer quantity, Map<String,BigDecimal> totals, List<String> trace,
                     Map<String,PurchasePlanner.Quote> quotes, String policyText) {
            this(type,text,products,citations,quantity,totals,trace,quotes,policyText,null);
        }
        public Reply(String type, String text, List<Catalog.Offer> products, List<Knowledge.Evidence> citations,
                     Integer quantity, Map<String,BigDecimal> totals, List<String> trace,
                     Map<String,PurchasePlanner.Quote> quotes) {
            this(type,text,products,citations,quantity,totals,trace,quotes,null,null);
        }
        public Reply withPolicy(Optional<Knowledge.Evidence> evidence) {
            return new Reply(type,text,products,evidence.stream().toList(),quantity,totals,trace,quotes,
                evidence.map(Knowledge.Evidence::excerpt).orElse("当前缺少有效条款，需人工确认。"),reviewDraft);
        }
        public Reply(String type, String text, List<Catalog.Offer> products, List<Knowledge.Evidence> citations,
                     Integer quantity, Map<String,BigDecimal> totals, List<String> trace) {
            this(type,text,products,citations,quantity,totals,trace,Map.of());
        }
        /** 便捷构造：非购买类回复没有包数与合计。/ Convenience constructor for replies without quantity or totals. */
        Reply(String type, String text, List<Catalog.Offer> products, List<Knowledge.Evidence> citations) {
            this(type,text,products,citations,null,Map.of(),List.of());
        }
        /** 纯提示类回复：没有商品、引用、包数与合计。/ Message-only reply carrying no products, citations, quantity or totals. */
        static Reply message(String type, String text) { return new Reply(type,text,List.of(),List.of()); }
    }
    /**
     * 回答结果 / Answer result.
     *
     * @param filter 合并后的检索条件；调用方必须保存并在下一轮传回，缺失会导致追问上下文丢失。
     *               Merged filter; callers must store it and pass it back next turn, otherwise
     *               follow-up context is lost.
     * @param reply  本轮回复 / this turn's reply
     */
    public record Result(Filter filter, Reply reply, boolean preserveContext, LanguageModel.BasketMemory basket, ShoppingState shopping) {
        public Result(Filter filter, Reply reply, boolean preserveContext, LanguageModel.BasketMemory basket) {
            this(filter, reply, preserveContext, basket, null);
        }
        public Result(Filter filter, Reply reply, boolean preserveContext) { this(filter,reply,preserveContext,null); }
        public Result(Filter filter, Reply reply) {
            this(filter,reply,false);
        }
    }
    /** 商品目录；同时负责门店范围校验与品牌词表。/ Product catalog; also enforces store scoping and brand vocabulary. */
    private final Catalog catalog;
    /** 已审核资料的检索与可见性判断 / approved-source search and visibility checks. */
    private final Knowledge knowledge;
    /** 意图解析与证据选择，是流程中唯一的不确定性来源 / intent parsing and evidence selection, the only nondeterministic dependency. */
    private final LanguageModel model;
    /** 已知购买包数时执行价格/库存核验循环 / runs the price/stock verification loop when a pack count is known. */
    private final PurchasePlanner purchases;
    /** 各门店库存采集的运行状态（如运维暂停）/ per-store stock-collection state (e.g. paused by ops). */
    private final StoreStockMode stockMode;
    /** 受控的商品操作循环（模型逐轮发起工具调用）/ the controlled product operation loop (model issues one tool call per round). */
    private final GuideOperationLoop loop;
    /** 多款混搭与预算续办规划器 / planner for mixed multi-SKU purchases and budget carry-over. */
    private final MixedPurchasePlanner baskets;
    private final ShoppingPlanner shopping;

    /**
     * 构造器注入依赖 / Constructor injection of collaborators.
     *
     * @param catalog   商品目录 / the product catalog
     * @param knowledge 审核资料索引 / the approved-source index
     * @param model     语言模型 / the language model
     * @param purchases 购买规划器 / the purchase planner
     */
    public Guide(Catalog catalog, Knowledge knowledge, LanguageModel model, PurchasePlanner purchases, StoreStockMode stockMode, GuideOperationLoop loop, MixedPurchasePlanner baskets, ShoppingPlanner shopping) {
        this.catalog = catalog;
        this.knowledge = knowledge;
        this.model = model;
        this.purchases = purchases;
        this.stockMode = stockMode;
        this.loop = loop;
        this.baskets = baskets;
        this.shopping = shopping;
    }

    /**
     * 回答一个问题，并返回新的可继承条件 / Answer one question and return the filter to carry forward.
     *
     * <p>处理顺序 / Pipeline:
     * <ol>
     *   <li>危急症状本地快路（不依赖模型）/ local red-flag fast path (no model call)</li>
     *   <li>识别问题中提到的品牌，供后续消歧 / detect brand mentions for later disambiguation</li>
     *   <li>模型解析出 {@link LanguageModel.Plan}，空意图直接 503 / parse the plan; null intent means 503</li>
     *   <li>安全意图、门店越权、知识问答三类分支 / safety, cross-store and knowledge branches</li>
     *   <li>槽位校验（包数、金额）后合并出新的 {@link Filter} / validate slots, then merge a new filter</li>
     *   <li>品牌与预算语义的追问 / clarify questions for brands and budget semantics</li>
     *   <li>门店启用规划器且意图匹配时，交给 {@link ShoppingPlanner} 的工具循环 / hand to {@link ShoppingPlanner} when the store is enabled and the intent matches</li>
 *   <li>已知包数走购买规划，否则做普通目录检索 / purchase planning when quantity is known, catalog lookup otherwise</li>
     * </ol>
     *
     * @param question 用户原话 / the raw user question
     * @param store    当前登录账号所属门店，所有数据访问都被限制在该门店内 /
     *                 store of the authenticated account; all data access is scoped to it
     * @param context 上一轮已确认的条件与等待导购回答的问题
     * @return 本轮回复 + 下一轮要继承的条件 / this turn's reply plus the filter for the next turn
     * @throws ResponseStatusException {@code 503} 模型输出不可用；库存故障由下层转为降级回复。
     *                                 503 when model output is unusable; stock faults are converted
     *                                 to a degraded reply below.
     */
    public Result answer(String question, Store store, LanguageModel.Context context) {
        Filter previous = context.conditions();
        // 危急症状走本地硬编码快路：不等模型、不改变已有条件，先保证安全。 / Red-flag symptoms short-circuit locally: no model wait, filter untouched.
        if (List.of("呼吸困难","抽搐","意识不清","严重脱水","喘不过气").stream().anyMatch(question::contains))
            return risk(previous);
        if (StoreSecurity.mentionsOtherStore(store, question)) return denied(previous);
        // 从目录词表里找出问题提到的品牌，稍后用于“要查还是排除”的消歧。 / Collect brand names from the catalog vocabulary; used later to disambiguate include vs exclude.
        var mentioned = catalog.mentionedBrands(store,question);
        // 规划器启用时用它的 30 秒预算；否则用旧操作循环的预算。一级分流也计入同一条 deadline。
        // Use the planner's 30s budget when enabled; otherwise the legacy loop's. Routing counts against the same deadline.
        long deadline = shopping.enabled(store) ? shopping.deadline() : loop.deadline(store);
        var plan = deadline == Long.MAX_VALUE ? model.interpret(question, store.id(), context, mentioned)
            : model.interpret(question, store.id(), context, mentioned, GuideOperationLoop.remaining(deadline));
        // 模型只解析意图与槽位；空意图说明输出不可用，交给前端提示重试。/ The model only extracts intent and slots; a null intent is unusable output, so fail fast.
        if (plan.intent() == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型输出无效");
        if (plan.intent() == LanguageModel.Intent.RISK) return risk(previous);
        // 防止跨店查询：模型解析出的门店必须与登录账号所属门店一致。/ Block cross-store access: the planned store must match the authenticated store.
        if (plan.store() != null && !store.id().equals(plan.store()))
            return denied(previous);
        if (plan.intent() == LanguageModel.Intent.KNOWLEDGE || plan.intent() == LanguageModel.Intent.REVIEW_POLICY) {
            boolean resume = plan.intent() == LanguageModel.Intent.REVIEW_POLICY && context.reviewQuestion()!=null;
            String query = resume ? context.reviewQuestion()+"；本轮只核对售后规定："+question : question;
            var hits = resume ? knowledge.searchPolicies(store.id(),query) : knowledge.search(store.id(),query);
            var hit = selectVisible(store,query,hits);
            return new Result(previous,hit.map(e -> new Reply("knowledge",e.excerpt(),List.of(),List.of(e)))
                .orElseGet(() -> Reply.message("no_evidence","现有审核资料不足以回答这个问题。")),false,context.basket(),context.shopping());
        }
        // 从规划器切回旧路径时，上一轮的硬授权（最低保留/拒绝换牌）不能静默丢失；宁可要求新开对话。
        // When switching from the planner back to the legacy path, previous hard consents must not silently disappear; ask for a new conversation.
        if (!shopping.enabled(store) && context.shopping()!=null &&
            (context.shopping().minimumPacks()>0 || context.shopping().mix()==ShoppingState.Consent.NO ||
             context.shopping().substitute()==ShoppingState.Consent.NO)) {
            return new Result(previous, Reply.message("clarify","本轮已切回同款查询。请新开对话确认品牌和购买数量。"),true);
        }
        // 只有门店启用、槽位完整且意图匹配时才交给规划器；其余继续走旧商品路径。
        // Hand to the planner only when the store is enabled, slots are complete and the intent matches; otherwise keep the legacy path.
        var product = shopping.supports(store, plan)
            ? shopping.answer(question, store, context, plan, deadline)
            : answerProduct(question,store,context,mentioned,plan,deadline);
        if (plan.intent() != LanguageModel.Intent.PRODUCT_POLICY) return product;

        String clause = plan.policyQuestion();
        String query = clause != null && !clause.isBlank() && question.contains(clause) ? clause : question;
        Optional<Knowledge.Evidence> policy;
        try {
            // Preserve the original context (including negation) when deciding whether a clause applies.
            policy = selectVisible(store,"只核对下列原问中的售后问题：" + question,knowledge.searchPolicies(store.id(),query));
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode()!=HttpStatus.SERVICE_UNAVAILABLE && ex.getStatusCode()!=HttpStatus.GATEWAY_TIMEOUT) throw ex;
            policy = Optional.empty();
        }
        return new Result(product.filter(),product.reply().withPolicy(policy),product.preserveContext(),product.basket(),product.shopping());
    }

    /**
     * 在候选中选中“既被模型选中、又对当前门店可见”的那一条资料 / Pick the one hit that both the model selected and the store may see.
     *
     * <p>双重保险：先让模型在命中里挑一个 id，再本地校验该 id 确实在命中且对该门店可见，避免模型越权引用。
     * Double guard: let the model choose an id among hits, then locally verify that id is in the hits and
     * visible to the store, preventing unauthorized citations.
     *
     * @param store    当前门店 / the current store
     * @param question 用于让模型选择的原话 / the question used for model selection
     * @param hits     检索到的候选资料 / retrieved candidate sources
     * @return 选中的可见资料，或空 / the selected visible source, or empty
     */
    private Optional<Knowledge.Evidence> selectVisible(Store store,String question,List<Knowledge.Evidence> hits) {
        if (hits.isEmpty()) return Optional.empty();
        String id = model.selectEvidence(question,hits);
        return hits.stream().filter(hit -> hit.id().equals(id) && knowledge.visible(store.id(),hit)).findFirst();
    }

    /**
     * 商品意图的主处理流程 / Main handler for product intents.
     *
     * <p>先做意图与槽位兜底（澄清、校验），再决定走“混搭规划”“操作循环”还是“普通目录查询”，
     * 并处理指代（第几款/当前款/换一批）与售后复核的定位。
     * Runs intent/slot guards first (clarify, validate), then routes to mixed-basket planning, the
     * operation loop, or plain catalog lookup, while resolving references (Nth/current/new-list) and
     * after-sales review targeting.
     *
     * @param question  原话 / the question
     * @param store     当前门店 / the current store
     * @param context   上一轮上下文 / previous context
     * @param mentioned 原话提到的品牌 / brands mentioned
     * @param plan      本轮解析建议 / this turn's plan
     * @param deadline  本轮截止时刻 / this turn's deadline
     * @return 本轮结果 / this turn's result
     */
    private Result answerProduct(String question,Store store,LanguageModel.Context context,
                                 Set<String> mentioned,LanguageModel.Plan plan,long deadline) {
        Filter previous = context.conditions();
        // OTHER = 模型无法归入任何明确意图（既不像商品、也没在查资料/售后）→ 只追问目标，不做任何检索。 / OTHER = the model could not classify the question into any explicit intent, so just ask for the target without any lookup.
        if (plan.intent() == LanguageModel.Intent.OTHER)
            return new Result(previous,Reply.message("clarify","你想了解哪款商品，或查询哪方面的护理资料？"));
        // basketIntent：本轮是否属于“购物篮 / 混搭 / 续办”类需求，来自三种来源：
        //   1) MIXED_BASKET    —— 顾客想一次买多款不同的 SKU（混搭）；
        //   2) CONTINUE_BASKET —— 接着上一轮的篮子或预算继续加购（续办）；
        //   3) PRODUCT + PREFER_ORIGINAL + 正好 2 包 —— 普通商品意图，但“优先原品牌、允许同尺码换款”且只要 2 包，
        //      原款缺货时就会演变成“两款各买若干包”的混搭入口，所以也按篮子对待。
        //   包数取值“本轮优先、否则沿用上一轮”，这样顾客只说“就要那个”时也能用历史包数判断。
        // basketIntent marks basket / mixed / carry-over turns from three sources: (1) MIXED_BASKET = buy several
        // different SKUs at once; (2) CONTINUE_BASKET = add to the previous basket/budget; (3) PRODUCT with
        // PREFER_ORIGINAL and exactly 2 packs = an ordinary turn that becomes a two-SKU mix when the original is
        // out of stock, so it counts as a basket. The pack count prefers this turn's value and falls back to the
        // previous turn's, so a bare "that one" still scores with history.
        boolean basketIntent = switch (plan.intent()) {
            case MIXED_BASKET, CONTINUE_BASKET -> true; // 混搭 / 续办 直接算篮子 / mixed / carry-over count as baskets
            case PRODUCT -> plan.brandChoice()==Catalog.BrandChoice.PREFER_ORIGINAL && Objects.equals(plan.quantity()!=null ? plan.quantity() : previous.quantity(),2); // 优先原品牌 + 2 包 → 潜在混搭 / prefer-original + 2 packs → potential mix
            default -> false; // 其余意图都不是篮子 / every other intent is not a basket
        };
        // 篮子需求 + 门店未启用操作循环（deadline==Long.MAX_VALUE 表示不在白名单、走确定性路径）+ 又不是普通 PRODUCT：
        // 这类门店只能“同款多包核算”，不支持多款混搭，因此追问先查哪一款、几包。
        // Basket need on a store WITHOUT the operation loop (deadline==Long.MAX_VALUE means not whitelisted, deterministic
        // path) and not a plain PRODUCT turn: such stores can only price same-SKU multi-packs, not multi-SKU mixes, so ask.
        if (basketIntent && deadline == Long.MAX_VALUE && plan.intent()!=LanguageModel.Intent.PRODUCT)
            return new Result(previous,Reply.message("clarify","当前支持同一款商品多包核算。先查哪一款、几包？"));
        // 包数必须是正整数。/ Pack count must be a positive integer.
        if (plan.quantity()!=null && plan.quantity()<1)
            return new Result(previous,Reply.message("clarify","请提供大于零的整数包数。"));
        if (invalidAmount(plan.budget()) || invalidAmount(plan.totalBudget()))
            return new Result(previous,Reply.message("clarify","请提供非负的预算金额，精确到分。"));
        // 合并历史条件与本轮槽位；即使后面追问，也要把部分条件带下去。/ Merge history with this turn's slots and carry partial conditions into clarifications.
        boolean review = plan.intent() == LanguageModel.Intent.REVIEW;
        var conditions = review ? previous : merge(previous,plan,question);
        // 门店启用操作循环（deadline 有效）且是篮子意图 → 交给混搭/续办规划器 baskets，处理多款组合与预算续办。 / Loop enabled and a basket intent → hand to the mixed planner for multi-SKU combinations and budget carry-over.
        if (basketIntent && deadline != Long.MAX_VALUE)
            return baskets.answer(question, store, context, plan, conditions, mentioned, deadline);
        // 门店启用循环 + 普通商品意图 + 完全没有“整单替代/品牌偏好”（brandChoice 两轮都为空）→ 走受控操作循环，
        // 让模型逐轮核验单款；一旦有 brandChoice（如 PREFER_ORIGINAL），则留给后面的“整单替代”分支处理。
        // Loop enabled + plain product intent + no brand-choice/size-substitution in either turn → run the operation
        // loop so the model verifies one item per round; when a brandChoice exists, leave it to the substitution branch below.
        if (deadline != Long.MAX_VALUE && plan.intent() == LanguageModel.Intent.PRODUCT
                && conditions.brandChoice() == null && previous.brandChoice() == null) {
            return loop.run(question, store, context, plan, conditions, deadline,
                filter -> queryProducts(question, store, mentioned, plan, filter, deadline));
        }
        // 第 4 个参数 namedStockoutRequest：仅当“上一轮没有展示列表 + 本轮给了品牌/品类/尺码”时视为首轮直接点名购买，
        // 此时用户给的包数不代表列表位置（见 reference 的说明）。
        // 4th arg namedStockoutRequest: true only when there was no shown list yet and this turn supplies brand/category/size,
        // i.e. a first-turn named purchase where the pack count is NOT a list position (see reference()).
        var reference = reference(question,plan.reference(),mentioned,
            context.displayedSkus().isEmpty() && plan.brandChoice()!=null && plan.category()!=null && plan.size()!=null);
        String selected = previous.selectedSku();
        if (reference != null) {
            // 按指代类型决定 selected（要核验/查询的那一款的 SKU）。 / Decide `selected` (the SKU to verify/query) by reference kind.
            switch (reference.kind()) {
                case POSITION -> {
                    // “第 N 款”：必须落在已展示列表范围内，否则无法定位 → 澄清。 / "The Nth": must be within the shown list, else clarify.
                    Integer position = reference.position();
                    if (position == null || position < 1 || position > context.displayedSkus().size())
                        return clarifySelection(conditions,context.displayedSkus().size(),review);
                    selected = context.displayedSkus().get(position-1); // 列表从 1 开始编号 / the list is 1-based
                }
                case CURRENT -> {
                    // “这款/它”：沿用已选中款；没有选中但列表仅一款时可默认它；否则无法唯一定位 → 澄清。 / "This/it": reuse the selected SKU; default only if a single item exists; else clarify.
                    if (selected == null && context.displayedSkus().size()==1) selected = context.displayedSkus().getFirst();
                    if (selected == null || !context.displayedSkus().contains(selected))
                        return clarifySelection(conditions,context.displayedSkus().size(),review);
                }
                case NEW_LIST -> selected = null; // “换一批”：清空选中，重新出列表 / "Next batch": clear the selection and re-list.
            }
        } else if (!conditions.sameProducts(previous)) {
            // 没有显式指代，但条件变了（品类/尺码/品牌与上轮不同）→ 原选中款已不属于新结果集，清空。 / No explicit reference but conditions changed vs last turn → the old selection no longer applies; clear it.
            selected = null;
        }
        if (review) {
            // 售后复核：必须能唯一定位到一款“已展示”商品，否则无法建复核草稿。 / After-sales review: must uniquely locate one shown item, else no draft can be built.
            var displayed = context.displayedSkus();
            if (selected == null && displayed.size()==1) selected = displayed.getFirst(); // 仅一款时可直接定位 / a single shown item can be auto-located
            if (selected == null || !displayed.contains(selected))
                return clarifySelection(previous,displayed.size(),true);
            if (!mentioned.isEmpty()) {
                // 原话里带品牌时，品牌还必须能唯一匹配本店一款，否则视为定位不清。 / When a brand is mentioned, it must uniquely match one store item, else the target is unclear.
                var brands = new Filter(null,null,null,false,mentioned,Set.of(),null,null,null,null,selected);
                if (mentioned.size()!=1 || catalog.search(store,brands).isEmpty())
                    return clarifySelection(previous,displayed.size(),true);
            }
            return new Result(previous.select(selected),Reply.message("review_draft","请核对复核草稿，确认后提交给本店售后。"));
        }
        var filter = selected == null ? conditions : conditions.select(selected);
        if (selected!=null && (plan.brandChoice()!=null || previous.brandChoice()!=null) && !review) {
            // 整单替代（有 brandChoice）前，必须用本店目录核对选中款确实存在、且品牌与顾客提及的一致，否则澄清。 / Before a size-substitution order, confirm the selected SKU exists in this store and matches the mentioned brand, else clarify.
            // Resolve a displayed replacement through this store's catalog before narrowing a follow-up.
            var row = catalog.listedProduct(store,selected);
            if (row.isEmpty() || (!mentioned.isEmpty() && !mentioned.contains(row.get().brand())))
                return clarifySelection(previous,context.displayedSkus().size(),false);
            var item = row.get();
            // 用“选中款的真实品类/尺码/品牌”重建条件，把替代范围收窄到与原款同规格。 / Rebuild the filter from the selected item's real category/size/brand to narrow substitution to the same spec.
            filter = new Filter(item.category(),item.size(),filter.budget(),true,Set.of(item.brand()),filter.excluded(),
                filter.quantity(),filter.totalBudget(),filter.pendingBudget(),filter.promotions(),selected,plan.brandChoice());
        }
        // 走到这里：门店没启用循环，或存在品牌偏好等特殊分支 → 用确定性路径收尾（deadline 传 MAX 表示不再受循环超时约束）。 / Reached here for stores without the loop or special branches like brand preference → finish on the deterministic path (MAX deadline = no loop timeout).
        return queryProducts(question, store, mentioned, plan, filter, Long.MAX_VALUE);
    }

    /**
     * 执行商品检索或核验，返回最终回复 / Run product lookup or verification and return the final reply.
     *
     * <p>先做轻量的语义兜底（品牌确认、金额语义、包数、尺码等），再按是否已知包数分流：
     * 已知包数 → 价格/库存核验；未知包数 → 目录过滤列表。库存采集暂停或数据源故障时降级为可重试话术。
     * Light semantic guards first (brand confirmation, amount semantics, pack count, size), then branch
     * by whether the pack count is known: known → price/stock verification; unknown → catalog filter.
     * When stock collection is paused or the source fails, degrade to retryable wording.
     *
     * @param question  原话 / the question
     * @param store     当前门店 / the current store
     * @param mentioned 原话提到的品牌 / mentioned brands
     * @param plan      本轮解析建议 / this turn's plan
     * @param filter    合并后的条件 / the merged filter
     * @param deadline  本轮截止时刻 / this turn's deadline
     * @return 本轮结果 / this turn's result
     */
    private Result queryProducts(String question, Store store, Set<String> mentioned, LanguageModel.Plan plan,
                                 Filter filter, long deadline) {
        // 库存采集被运维暂停时，不能给可购买结论，统一转人工核实。 / When stock collection is paused, never claim availability; route to manual verification.
        if (stockMode.isPaused(store.id())) return manualStock(filter);
        var unresolved = new LinkedHashSet<>(mentioned);
        unresolved.removeAll(filter.brands());
        unresolved.removeAll(filter.excluded());
        if (plan.allow()!=null) unresolved.removeAll(plan.allow());
        if (deadline != Long.MAX_VALUE && filter.selectedSku()!=null && !unresolved.isEmpty()) {
            // A brand can identify a displayed row without creating a persistent brand preference.
            catalog.listedProduct(store, filter.selectedSku()).ifPresent(row -> unresolved.remove(row.brand()));
        }
        // 问题里提到、但既没被确认查询也没被确认排除的品牌 → 必须追问。/ Brands mentioned but neither included nor excluded require an explicit answer.
        if (!unresolved.isEmpty())
            return new Result(filter,Reply.message("clarify","请确认要查询还是排除品牌“" + String.join("、",unresolved) + "”？"));
        // 金额语义不明（每包上限还是总预算）时先问清，绝不猜测。/ Ambiguous cap (per-pack limit vs total budget) is asked, never guessed.
        if (filter.brandChoice()==Catalog.BrandChoice.SIZE_ONLY)
            return new Result(filter,Reply.message("clarify","当前整单替代支持同尺码换款。若要查询其他尺码，请指定尺码和原品牌。"));
        if (filter.pendingBudget()!=null)
            return new Result(filter,Reply.message("clarify",filter.pendingBudget()+" 元是每包上限，还是购买这些商品的总预算？"));
        // 有总预算却不知道买几包，无法核算。/ A total budget without a pack count cannot be verified.
        if (Boolean.TRUE.equals(filter.promotions()) && filter.quantity()==null)
            return new Result(filter,Reply.message("clarify","要核实本店活动，顾客想买同款几包？"));
        if (filter.totalBudget()!=null && filter.quantity()==null)
            return new Result(filter,Reply.message("clarify","按这个总预算，顾客想买同款几包？"));
        // 要推荐尺码但还没拿到尺码。/ Size recommendation requested without a size.
        if (plan.intent() == LanguageModel.Intent.RECOMMEND_SIZE && filter.size() == null)
            return new Result(filter,Reply.message("clarify","顾客需要什么尺码？可以直接告诉我包装上标的尺码。"));
        // 透气性等卖点常不在已审核资料里，回答时统一附上缺失说明。/ Attributes like breathability are often absent from approved data, so answers note the gap.
        String missing = question.contains("透气") ? "透气性" : plan.missingField();
        try {
            if (filter.brandChoice()!=null) {
                if (filter.category()==null || filter.size()==null || filter.brands().isEmpty() || filter.quantity()==null)
                    return new Result(filter,Reply.message("clarify","请补充原商品的品类、尺码、品牌和所需包数，以便核验整单库存。"));
                return purchases.checkOriginal(store,filter);
            }
            if (filter.quantity()!=null) {
                // 已知包数：先做价格/库存核验，再给出可购买结论。/ With a known pack count, verify price and stock before claiming availability.
                var reply = deadline == Long.MAX_VALUE ? purchases.run(store, filter)
                    : purchases.verify(store, filter, deadline);
                if (!reply.products().isEmpty())
                    reply = new Reply(reply.type(),describeMissing(reply.text(),missing),reply.products(),
                        reply.citations(),reply.quantity(),reply.totals(),reply.trace(),reply.quotes());
                return new Result(filter,reply);
            }
            // 未指定包数：只做轻量筛选（品类/尺码/品牌/预算/在库）。/ No pack count: lightweight filtering only (category/size/brand/budget/stock).
            var rows = catalog.query(store, store.id(), filter, GuideOperationLoop.remaining(deadline));
            if (rows.isEmpty()) return new Result(filter,Reply.message("empty","本店没有符合当前条件的商品。要调整预算或品牌吗？"));
            String message = "本店有 " + rows.size() + " 款商品符合当前筛选条件。";
            return new Result(filter,new Reply("products",describeMissing(message,missing),rows,List.of()));
        } catch (StoreStockMode.Paused paused) {
            return manualStock(filter);
        } catch (ResponseStatusException ex) {
            // 库存数据源故障降级为可重试提示；其它异常继续上抛，避免掩盖真实问题。/ A stock-source fault degrades to a retryable reply; other errors propagate.
            if (ex.getStatusCode()==HttpStatus.GATEWAY_TIMEOUT)
                return new Result(filter,Reply.message("stock_unavailable","库存暂无法确认，请稍后再查或请店员核实。"));
            if (ex.getStatusCode()!=HttpStatus.SERVICE_UNAVAILABLE) throw ex;
            return new Result(filter,Reply.message("stock_unavailable","库存暂无法确认，请稍后重新查询。"));
        }
    }

    /**
     * 结合原话与模型解析，裁决“用户到底在指哪一款” / Decide which item the user refers to, fusing wording and model output.
     *
     * <p>优先信任原话里显式的序号：即使模型漏掉或改动了 position，也按字面序号纠正；连续出现“第 N 款…
     * 改成第 M 款”时，只有措辞确实是“改/换”且模型序号一致才采用 M，否则视为无效序号 0。
     * Trusts the explicit ordinal in the wording first: even if the model drops or changes position, the
     * literal ordinal corrects it. In "the Nth ... change to the Mth", M is adopted only when the wording
     * is truly "change/switch" and the model's ordinal agrees; otherwise it becomes the invalid ordinal 0.
     *
     * <p>其余情况依次识别“换一批”（新列表）、“这款”（当前款），否则回退到模型的解析结果。
     * Otherwise it detects "next batch" (new list), "this one" (current), and finally falls back to the model.
     *
     * @param question             原话 / the question
     * @param parsed               模型解析出的指代，可为 {@code null} / the model's parsed reference, possibly {@code null}
     * @param brands               原话提到的品牌 / mentioned brands
     * @param namedStockoutRequest 是否为首轮直接点名购买（此时包数不代表位置）/ whether this is a first-turn named purchase (packs are not a position)
     * @return 裁决后的指代或 {@code null} / the resolved reference or {@code null}
     */
    static LanguageModel.Reference reference(String question, LanguageModel.Reference parsed, Set<String> brands, boolean namedStockoutRequest) {
        var match = POSITION.matcher(question);
        if (match.find()) {
            String number = java.text.Normalizer.normalize(match.group(1), java.text.Normalizer.Form.NFKC);
            int position = position(number);
            int end = match.end();
            if (match.find()) {
                String change = question.substring(end,match.start()).strip();
                int target = position(java.text.Normalizer.normalize(match.group(1),java.text.Normalizer.Form.NFKC));
                boolean confirmed = change.matches("[，,。；;、 ]*(现在|还是决定|我想)?(改|换)(成|为|选|回)?")
                    && parsed != null && parsed.kind()==LanguageModel.ReferenceKind.POSITION
                    && Objects.equals(parsed.position(),target) && !match.find();
                position = confirmed ? target : 0;
            }
            return new LanguageModel.Reference(LanguageModel.ReferenceKind.POSITION,position);
        }
        if (question.contains("换一批")) return new LanguageModel.Reference(LanguageModel.ReferenceKind.NEW_LIST,null);
        if (brands.isEmpty() && (question.contains("这款") || question.contains("这一款")))
            return new LanguageModel.Reference(LanguageModel.ReferenceKind.CURRENT,null);
        // A first-turn purchase can name the product directly. Pack counts do not identify list positions.
        if (namedStockoutRequest && !brands.isEmpty()) return null;
        return parsed != null && parsed.kind() != null ? parsed : null;
    }

    /**
     * 把序号文本转成整数，支持阿拉伯数字与 1..99 的中文数字 / Convert ordinal text to an int; supports digits and Chinese numerals 1..99.
     *
     * @param number 序号文本 / ordinal text
     * @return 对应整数；无法解析或越界返回 0 / the integer; 0 when unparseable or out of range
     */
    static int position(String number) {
        if (number.matches("[0-9]+")) {
            try { return Integer.parseInt(number); }
            catch (NumberFormatException outOfRange) { return 0; }
        }
        // The demo catalog has 50 products. Support Chinese ordinals up to 99.
        String digits = "零一二三四五六七八九";
        number = number.replace('两','二');
        for (int i=1; i<100; i++) {
            String ordinal = i<10 ? digits.substring(i,i+1)
                : (i<20 ? "" : String.valueOf(digits.charAt(i/10))) + "十"
                    + (i%10==0 ? "" : String.valueOf(digits.charAt(i%10)));
            if (number.equals(ordinal)) return i;
        }
        return 0;
    }

    /**
     * 生成“请确认第几款”的澄清回复 / Build the "which item?" clarification reply.
     *
     * @param previous 继承的条件 / the inherited filter
     * @param count    可选范围上限（已展示款数）/ the upper bound (number of shown items)
     * @param review   是否用于售后复核场景 / whether this is for the after-sales review scenario
     * @return {@code clarify} 类型结果 / a {@code clarify} result
     */
    static Result clarifySelection(Filter previous, int count,boolean review) {
        String prompt = count==0 ? "当前没有可定位的商品列表，请先列出本店商品。"
            : "请确认是列表中的第几款，可选第 1 至 " + count + " 款。";
        return new Result(previous,Reply.message("clarify",review ? "售后复核需要定位商品。"+prompt : prompt));
    }

    private static Result manualStock(Filter filter) {
        return new Result(filter, Reply.message("stock_manual", StoreStockMode.MANUAL_MESSAGE));
    }

    private static Result denied(Filter previous) {
        return new Result(previous, Reply.message("access_denied","该门店超出当前账号的查询权限。可以继续查询本店。"));
    }

    /**
     * 安全兜底回复 / Safety fallback reply.
     *
     * <p>保留原筛选条件，用户处理完风险后仍可继续刚才的查询。
     * The incoming filter is preserved so the shopping context survives after the risk is handled.
     *
     * @param filter 当前条件 / the current filter
     * @return {@code safety} 类型回复 / a reply of type {@code safety}
     */
    private static Result risk(Filter filter) {
        return new Result(filter,Reply.message("safety","请及时联系当地急救或前往医院就医。"));
    }

    /**
     * 在回复末尾补充“资料缺失”提示 / Append a "data missing" note to a reply.
     *
     * <p>只在确实缺少该字段时追加，不改变原有结论；字段为空则原样返回。
     * The note is appended only when the field is genuinely absent, never changing the
     * conclusion; a blank field returns the message unchanged.
     *
     * @param message 原始话术 / the original message
     * @param field   缺失的字段名，可能为 null / the missing field name, possibly null
     * @return 补充后的话术 / the annotated message
     */
    private static String describeMissing(String message, String field) {
        if (field==null || field.isBlank()) return message;
        return message + " 现有资料缺少可核实的“" + field + "”信息。";
    }

    /**
     * 合并历史条件与本轮模型解析结果 / Merge the carried filter with this turn's plan.
     *
     * <p>槽位优先级 / Slot precedence: 本轮显式值 > 历史值；{@code clear} 中的槽位被重置而不是继承。
     * This turn's explicit value beats history; slots listed in {@code clear} are reset
     * instead of inherited.
     *
     * <p>预算消歧是本方法最复杂的部分 / Budget disambiguation is the hard part:
     * <ol>
     *   <li>用措辞判断金额语义：“每包/单包/单价”为单价，“总预算/合计/总共…”为总价；两者同时出现且
     *       计划里给出 {@code totalBudget} 时，拆成“总预算 + 每包上限”。
     *       Wording decides the meaning: per-pack phrases mean a unit price, total phrases mean a
     *       total; when both appear and the plan carries a {@code totalBudget}, split them into a
     *       total cap plus a per-pack cap.</li>
     *   <li>本轮没有新金额时，用计划里的 {@code scope} 落实上一轮遗留的 {@code pendingBudget}。
     *       Without a new amount, resolve the previously pending cap using the plan's scope.</li>
     *   <li>仍无明确语义时按启发式落实：没买多包 → 单价；上一轮只有总预算 → 总价；上一轮只有单价 → 单价；
     *       都不满足就继续挂起，由 {@link #answer} 追问。
     *       Otherwise fall back to heuristics (single pack → unit price, previous total-only →
     *       total, previous unit-only → unit) and finally stay pending so {@link #answer} asks.</li>
     * </ol>
     *
     * @param old      上一轮继承的条件 / filter inherited from previous turns
     * @param p        本轮模型解析结果 / this turn's parsed plan
     * @param question 原始问题，用于关键词消歧 / the raw question used for wording heuristics
     * @return 新的条件对象；即使本轮只是追问也要保存 / the new filter; persist it even for clarifying turns
     */
    static Filter merge(Filter old, LanguageModel.Plan p, String question) {
        // clear 是模型识别出的“重置”指令，例如用户说“不限品牌”。/ "clear" carries reset intents such as "no brand restriction".
        var clear = p.clear()==null ? Set.of() : p.clear();
        var excluded = new HashSet<>(old.excluded());
        if (clear.contains("exclude")) excluded.clear();
        // 允许的品牌从排除集合里移除；明确排除的加进去。/ Allowed brands leave the exclusion set; explicitly excluded ones join it.
        if (p.allow()!=null) excluded.removeAll(p.allow());
        if (p.exclude()!=null) excluded.addAll(p.exclude());
        Integer quantity = value(p.quantity(),old.quantity(),clear.contains("quantity"));
        BigDecimal unit = clear.contains("budget") ? null : old.budget();
        // 关键词启发式：模型给出的 scope 只在金额本身缺失时兜底。/ Keyword heuristics first; the plan's scope only fills gaps when no amount is given.
        boolean perPack = List.of("每包","单包","每一包","一包最多","单价").stream().anyMatch(question::contains);
        boolean combined = List.of("总预算","合计","总共","一共","总价","总额","总计","加起来","一起不超过","总花费","总支出")
            .stream().anyMatch(question::contains) || COMBINED_AMOUNT.matcher(question).find();
        LanguageModel.Scope scope = perPack ? LanguageModel.Scope.UNIT : null;
        if (combined && !perPack) scope = LanguageModel.Scope.TOTAL;
        // The first release treats an unspecified cap as a unit price. Only explicit wording
        // can introduce a new total cap; a follow-up can inherit an already confirmed scope.
        // 首发版本把未说明语义的金额视为单价；只有明确措辞才会引入新的总预算，追问可继承已确认的语义。
        BigDecimal total = clear.contains("totalBudget") ? null : old.totalBudget();
        BigDecimal pending = clear.contains("budget") || clear.contains("totalBudget") ? null : old.pendingBudget();
        BigDecimal amount = p.budget()!=null ? p.budget() : p.totalBudget();
        // 同时提到“每包”和“总预算”且计划给出总预算：拆分为两种上限后继续。/ Both phrases present with a total in the plan: split into two caps.
        if (combined && perPack && p.totalBudget()!=null) {
            total = p.totalBudget();
            amount = p.budget();
            pending = null;
        }
        // 本轮没给金额时，用已确认的语义落实上一轮挂起的金额。/ Resolve the pending amount with a confirmed scope when this turn adds no number.
        if (amount==null && pending!=null) {
            if (scope==null) scope=p.scope();
            if (scope!=null) amount=pending;
        }
        if (amount!=null) {
            pending=null;
            if (scope==LanguageModel.Scope.UNIT) unit=amount;
            else if (scope==LanguageModel.Scope.TOTAL) total=amount;
            // 没有明确语义时：未买多包按单价；沿用上一轮唯一确定的语义；否则挂起等追问。/ Without scope: single pack → unit; inherit an unambiguous prior meaning; else stay pending.
            else if (quantity==null || quantity==1) unit=amount;
            else if (old.totalBudget()!=null && old.budget()==null) total=amount;
            else if (old.budget()!=null && old.totalBudget()==null) unit=amount;
            else pending=amount;
        }
        Boolean promotions = p.promotions()!=null ? p.promotions() : old.promotions();
        // A quantity plus a payable-price question asks for the store's effective price.
        // Preserve an explicit ordinary-price request, including one inherited from a prior turn.
        if (promotions==null && quantity!=null && List.of("多少钱","多少元","实付","到手价","一共多少").stream().anyMatch(question::contains)
                && List.of("原价","普通价","不算活动","不算优惠").stream().noneMatch(question::contains))
            promotions = true;
        var brandChoice = p.brandChoice();
        boolean newSelection = clear.contains("brands") || (p.brands()!=null && !p.brands().equals(old.brands()))
            || (p.reference()!=null && p.reference().kind()==LanguageModel.ReferenceKind.NEW_LIST);
        boolean suppliedSize = old.brandChoice()==Catalog.BrandChoice.SIZE_ONLY && p.size()!=null;
        if (brandChoice==null && !newSelection && !suppliedSize) brandChoice = old.brandChoice();
        return new Filter(value(p.category(),old.category(),clear.contains("category")),
            value(p.size(),old.size(),clear.contains("size")),unit,
            // inStock 未给出则继承；显式 clear 时回到 false。/ Inherit unless explicitly cleared, then default to false.
            p.inStock()!=null ? p.inStock() : old.inStock() && !clear.contains("inStock"),
            // 品牌集合同理：本轮优先，clear 置空，否则继承。/ Brands: this turn wins, clear empties them, otherwise inherit.
            p.brands()!=null ? p.brands() : clear.contains("brands") ? Set.of() : old.brands(), Set.copyOf(excluded),
            quantity,total,pending,promotions,null,brandChoice);
    }

    /**
     * 金额合法性校验 / Validate a budget amount.
     *
     * <p>负数、超过两位小数、或整数部分超过 12 位都判为无效，避免下游核算溢出或被误读。
     * Negative values, more than two decimals, or more than 12 integer digits are rejected to
     * avoid downstream overflow and misreading.
     *
     * @param amount 待校验金额，可能为 null / the amount to check, possibly null
     * @return 无效返回 {@code true} / {@code true} when invalid
     */
    static boolean invalidAmount(BigDecimal amount) {
        return amount!=null && (amount.signum()<0 || amount.stripTrailingZeros().scale()>2 || amount.precision()-amount.scale()>12);
    }

    /**
     * 槽位合并原语 / Slot merge primitive.
     *
     * @param next     本轮值，{@code null} 表示未提及 / this turn's value; {@code null} means absent
     * @param previous 继承值 / the inherited value
     * @param clear    是否重置 / whether to reset
     * @param <T>      槽位类型 / slot type
     * @return 新值优先；否则按 clear 决定重置还是继承 / the new value, or reset/inherited accordingly
     */
    private static <T> T value(T next,T previous,boolean clear) {
        if (next!=null) return next;
        return clear ? null : previous;
    }
}
