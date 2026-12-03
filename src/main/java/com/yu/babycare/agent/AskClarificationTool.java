package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.ShoppingBrain.Operation;

/**
 * ASK_CLARIFICATION：把追问原因变成一句具体问题 / Turn a clarification reason into one question.
 *
 * <p>只允许预定义的追问原因，并且要求条件或展示列表相比上一轮确实变化，防止原地重复追问。
 * Only predefined reasons are allowed, and conditions or the displayed list must have changed
 * since the previous turn, preventing repeated identical questions.
 */
final class AskClarificationTool {
    private final ToolContext ctx;

    AskClarificationTool(ToolContext ctx) {
        this.ctx = ctx;
    }

    void execute(String reason) {
        var state = ctx.state;
        var f = state.goal.filter();
        require(reason != null, "INVALID_CLARIFICATION");
        String prompt =
                switch (reason) {
                    case "AMBIGUOUS_SELECTION" ->
                            state.operation == Operation.SELECT_ITEM
                                            && state.reference.ambiguous()
                                            && !state.context.displayedSkus().isEmpty()
                                    ? "请确认当前列表中的第几款，共 "
                                            + state.context.displayedSkus().size()
                                            + " 款。"
                                    : null;
                    case "BUDGET_SCOPE" ->
                            f.pendingBudget() != null ? "请确认这是整单预算还是每包上限？" : null;
                    case "UNRESOLVED_BRAND" ->
                            !state.unresolved.isEmpty()
                                    ? "请确认要查询还是排除品牌“"
                                            + String.join("、", state.unresolved)
                                            + "”？"
                                    : null;
                    case "MISSING_QUANTITY" -> f.quantity() == null ? "想买几包？" : null;
                    case "CONFLICTING_CONDITIONS" ->
                            f.quantity() != null
                                            && state.goal.state().minimumPacks() > f.quantity()
                                    ? "保留原品牌的最低包数超过了购买总包数，想调整哪项要求？"
                                    : null;
                    case "MISSING_SIZE" ->
                            f.size() == null
                                            && state.operation == Operation.COMPARE
                                            && ctx.registry.lists.isEmpty()
                                    ? "需要什么尺码？"
                                    : null;
                    case "BRAND_CONSENT" ->
                            !state.reference.explicitSingleRequest()
                                            && (state.basketRequest
                                                    || !ctx.registry.candidates.isEmpty())
                                            && !f.brands().isEmpty()
                                            && (state.goal.state().mix()
                                                            == ShoppingState.Consent.UNKNOWN
                                                    || state.goal.state().substitute()
                                                            == ShoppingState.Consent.UNKNOWN)
                                    ? "可以整单换牌，还是保留一包原款与另一品牌混搭？"
                                    : null;
                    default -> null;
                };
        require(prompt != null, "INVALID_CLARIFICATION");
        // 条件、列表都没变时不允许重复问同一个问题，否则会把整轮预算耗在追问上。
        // Conditions and list unchanged means the same question may not be asked again; otherwise the turn budget is wasted on clarification.
        require(
                !reason.equals(state.goal.state().pending())
                        || !f.equals(state.context.conditions())
                        || !state.context.displayedSkus().equals(state.goal.state().pendingSkus()),
                "NO_PROGRESS");
        state.pending = reason;
        state.terminal = new Guide.Result(f, Guide.Reply.message("clarify", prompt));
    }
}
