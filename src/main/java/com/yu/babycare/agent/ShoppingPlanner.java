package com.yu.babycare.agent;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.agent.ShoppingBrain.*;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.*;
import com.yu.babycare.catalog.Catalog.*;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static com.yu.babycare.agent.ShoppingGoal.require;

@Component
class ShoppingPlanner {
    private static final Logger log=LoggerFactory.getLogger(ShoppingPlanner.class);
    private final ShoppingBrain brain;
    private final Catalog catalog;
    private final ShoppingQuotes quotes;
    private final PurchasePlanner purchases;
    private final StoreStockMode mode;
    private final ObjectMapper json;
    private final Set<String> stores;
    private final int maxSteps,maxTools;
    private final Duration timeout;
    private final boolean trace;

    ShoppingPlanner(ShoppingBrain brain,Catalog catalog,ShoppingQuotes quotes,PurchasePlanner purchases,
            StoreStockMode mode,ObjectMapper json,@Value("${babycare.planner.stores:}") Set<String> stores,
            @Value("${babycare.planner.max-steps:4}") int maxSteps,@Value("${babycare.planner.max-tools:6}") int maxTools,
            @Value("${babycare.planner.timeout:30s}") Duration timeout,@Value("${babycare.planner.trace:true}") boolean trace) {
        this.brain=brain; this.catalog=catalog; this.quotes=quotes; this.purchases=purchases;
        this.mode=mode; this.json=json; this.stores=Set.copyOf(stores); this.maxSteps=maxSteps;
        this.maxTools=maxTools; this.timeout=timeout; this.trace=trace;
    }
    boolean enabled(Store store) { return stores.contains(store.id()); }
    boolean supports(Store store, Plan plan) {
        return enabled(store) && plan.missingField()==null && switch(plan.intent()) {
            case PRODUCT, PRODUCT_POLICY, COMPARE, MIXED_BASKET, CONTINUE_BASKET -> true;
            default -> false;
        };
    }
    long deadline() { return System.nanoTime()+timeout.toNanos(); }
    Guide.Result answer(String question, Store store, Context context, Plan plan, long deadline) {
        if (mode.isPaused(store.id())) return new Guide.Result(context.conditions(),Guide.Reply.message("stock_manual",StoreStockMode.MANUAL_MESSAGE),true);
        ShoppingGoal goal;
        try { goal=ShoppingGoal.from(question,context,plan,catalog.mentionedBrands(store,question)); }
        catch (ShoppingGoal.Invalid invalid) {
            return new Guide.Result(context.conditions(),Guide.Reply.message("clarify","请确认购买包数和预算口径。"),true);
        }
        return new Turn(question,store,context,plan,goal,deadline).run();
    }

    private class Turn {
        final String question,id=Optional.ofNullable(MDC.get("messageId")).orElseGet(()->UUID.randomUUID().toString());
        final Store store;
        final Context context;
        final GuideOperationLoop.DisplayReference reference;
        final List<ChatMessage> history=new ArrayList<>();
        final Map<String,Offer> candidates=new LinkedHashMap<>();
        final Map<String,Guide.Result> lists=new LinkedHashMap<>();
        final Map<String,ShoppingQuotes.Quoted> offers=new LinkedHashMap<>();
        final Map<String,Object> cache=new HashMap<>();
        final Set<String> observations=new HashSet<>(),requests=new HashSet<>(),errors=new HashSet<>();
        final List<String> visibleTrace=new ArrayList<>();
        final long deadline;
        ShoppingGoal goal;
        Operation operation;
        BrandEdit acceptedEdit;
        Guide.Result terminal;
        String pending;
        int calls=1,tools,sequence;
        Turn(String question, Store store, Context context, Plan plan, ShoppingGoal goal,long deadline) {
            this.question=question; this.store=store; this.context=context; this.goal=goal; this.deadline=deadline;
            var displayed=catalog.displayedProducts(store,context.displayedSkus());
            reference=new GuideOperationLoop.DisplayReference(question,displayed,context,plan);
            history.add(SystemMessage.from(ShoppingBrain.INSTRUCTIONS));
            history.add(UserMessage.from(json.writeValueAsString(Map.of("原话",question,"本轮目标",goal.filter(),
                "约束",goal.state(),"解析建议",plan,"上轮追问",Objects.toString(context.pendingQuestion(),""),
                "上轮展示顺序",context.displayedSkus(),"展示商品",displayed))));
        }
        Guide.Result run() {
            String stop="STEP_LIMIT";
            while (calls<maxSteps && remaining()>0) {
                calls++;
                long start=System.nanoTime();
                ChatResponse response;
                try { response=brain.next(history,remaining()); }
                catch (TimeoutException e) {stop="MODEL_TIMEOUT";break;}
                catch (ResponseStatusException e) {
                    if (lists.isEmpty() && offers.isEmpty()) throw e;
                    stop="MODEL_UNAVAILABLE";break;
                }
                var usage=response.tokenUsage();
                var metrics=new LinkedHashMap<String,Object>();
                metrics.put("modelMs",elapsed(start)); metrics.put("model",response.modelName());
                metrics.put("inputTokens",usage==null?null:usage.inputTokenCount());
                metrics.put("outputTokens",usage==null?null:usage.outputTokenCount());
                event("model","decision",metrics);
                if (remaining()==0) {stop="DEADLINE";break;}
                var message=response.aiMessage();
                var actions=message.toolExecutionRequests();
                if (actions.isEmpty() || actions.size()>3 || actions.stream().anyMatch(r->r.id()==null || !requests.add(r.id()))) {
                    if (!errors.add("INVALID_STEP")) break;
                    history.add(UserMessage.from("请返回带唯一 ID 的工具调用。")); continue;
                }
                history.add(message);
                for (var req:actions) {
                    Object observation;
                    try {
                        require(actions.size()==1 || Set.of("CHECK_STOCK","SEARCH_PRODUCTS").contains(req.name()),"DEPENDENT_ACTIONS");
                        observation=execute(req);
                    } catch (ShoppingGoal.Invalid ex) {
                        observation=Map.of("error",ex.getMessage());
                        event("executor","rejected",Map.of("action",req.name(),"error",ex.getMessage()));
                        if (!errors.add(ex.getMessage())) return fallback(ex.getMessage());
                    } catch (StoreStockMode.Paused ex) {
                        return stopped("stock_manual",StoreStockMode.MANUAL_MESSAGE);
                    } catch (ResponseStatusException ex) {
                        if (ex.getStatusCode()!=HttpStatus.SERVICE_UNAVAILABLE && ex.getStatusCode()!=HttpStatus.GATEWAY_TIMEOUT) throw ex;
                        // Previously read availability must not be quoted after a failed recheck.
                        lists.clear(); offers.clear(); candidates.clear(); cache.clear();
                        observation=Map.of("status","UNKNOWN","instruction","库存待核实");
                        stop="STOCK_UNKNOWN";
                    }
                    if (mode.isPaused(store.id())) return stopped("stock_manual",StoreStockMode.MANUAL_MESSAGE);
                    if (terminal!=null) return delivered(terminal,"model","COMPLETED");
                    String oid="obs"+(++sequence);
                    observations.add(oid);
                    history.add(ToolExecutionResultMessage.from(req,json.writeValueAsString(Map.of("observation",oid,"conditionsAccepted",operation!=null,"result",observation))));
                }
            }
            return fallback(stop);
        }
        long remaining() { return GuideOperationLoop.remaining(deadline); }
        long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start); }
        void event(String actor,String kind,Object details) {
            if (trace) log.info("shoppingPlanner={}",json.writeValueAsString(Map.of("turnId",id,"stepId",calls,
                "actor",actor,"event",kind,"operation",Objects.toString(operation,""),"details",details)));
        }
        Object execute(ToolExecutionRequest req) {
            var args=GuideOperationLoop.arguments(json,req);
            require(args!=null && args.isObject(),"INVALID_ARGUMENTS");
            Step step;
            Action action;
            try { step=json.treeToValue(args,Step.class); action=Action.valueOf(req.name()); }
            catch (RuntimeException e) { throw new ShoppingGoal.Invalid("INVALID_SCHEMA"); }
            var proposed=step.operation()==null ? operation : step.operation();
            require(proposed!=null,"MISSING_OPERATION");
            if (operation==null) {
                require(ShoppingGoal.cited(question,step.evidence()),"INVALID_EVIDENCE");
                goal=goal.edit(step.change(),question);
                acceptedEdit=step.change();
            } else {
                require(step.change()==null || step.change().equals(acceptedEdit),"DELTA_ALREADY_APPLIED");
                if (proposed!=operation) require(step.working()!=null && observations.contains(step.working().observation()),"MISSING_OBSERVATION");
            }
            operation=proposed;
            require(remaining()>0,"DEADLINE");
            String evidence=step.evidence();
            event("model","action",Map.of("action",action,"request",req.id(),"observation",step.working()==null ? "" :
                Objects.toString(step.working().observation(),""),"evidenceLength",evidence==null ? 0 : evidence.length()));
            long start=System.nanoTime();
            Object result;
            if (action==Action.ASK_CLARIFICATION) { clarify(step.reason()); result="ASK"; }
            else if (action==Action.FINALIZE) { terminal=present(step.results()); result="FINALIZE"; }
            else {
                require(++tools<=maxTools,"TOOL_LIMIT");
                String key=json.writeValueAsString(Arrays.asList(action,operation,step.baskets(),step.phrase()));
                if (cache.containsKey(key)) return cache.get(key);
                result=switch(action) {
                    case SEARCH_PRODUCTS -> search();
                    case CHECK_STOCK -> select(args);
                    case QUOTE_CANDIDATES -> quote(step.baskets());
                    default -> throw new ShoppingGoal.Invalid("INVALID_ACTION");
                };
                cache.put(key,result);
            }
            visibleTrace.add("模型动作 · "+action);
            event("executor","validated",Map.of("action",action,"request",req.id(),"toolMs",elapsed(start),"observation","obs"+(sequence+1)));
            return result;
        }
        Object search() {
            require(operation==Operation.REFINE_LIST || operation==Operation.COMPARE,"INCOMPATIBLE_OPERATION");
            if (operation==Operation.REFINE_LIST) {
                require(!reference.explicitSingleRequest(),"ITEM_REFERENCE_REQUIRES_RESOLUTION");
                if (goal.state().minimumPacks()==0 && (goal.filter().brandChoice()==null ||
                    goal.filter().brandChoice()==BrandChoice.REQUIRE_ORIGINAL) && !goal.namedComparison())
                    return listing(goal.filter().select(null));
            }
            var f=goal.candidates(true);
            var rows=catalog.check(store,catalog.search(store,f),true,remaining());
            var signed=new LinkedHashMap<String,Offer>();
            for (var row:rows) {
                String ref=id.substring(0,8)+"-"+row.sku();
                signed.put(ref,row);
            }
            candidates.putAll(signed);
            var visible=new LinkedHashMap<String,Object>();
            signed.forEach((ref,row)->visible.put(ref,Map.of("brand",row.brand(),"name",row.name(),
                "availablePacks",row.packs(),"unitPrice",row.price())));
            return Map.of("status",rows.isEmpty()?"EMPTY":"OK","candidates",visible,
                "constraints",goal.state(),"scope",goal.filter());
        }
        Object select(tools.jackson.databind.JsonNode args) {
            require(operation==Operation.SELECT_ITEM,"INCOMPATIBLE_OPERATION");
            String sku=reference.resolve(args);
            require(sku!=null && catalog.search(store,goal.filter().select(sku)).contains(sku),"NO_RESOLVABLE_ITEM");
            return listing(goal.filter().select(sku));
        }
        Object listing(Filter filter) {
            require(filter.pendingBudget()==null,"BUDGET_SCOPE");
            require(filter.quantity()!=null || filter.totalBudget()==null,"MISSING_QUANTITY");
            Guide.Reply reply;
            if (filter.quantity()!=null) reply=purchases.verify(store,filter,deadline);
            else {
                var rows=catalog.query(store,store.id(),filter,remaining());
                reply=new Guide.Reply(rows.isEmpty()?"empty":"products",rows.isEmpty()?"本店没有符合条件的商品。":"本店核验结果如下。",rows,List.of());
            }
            String ref=id.substring(0,8)+"/L"+lists.size();
            lists.put(ref,new Guide.Result(filter,reply));
            return Map.of("resultId",ref,"status",reply.type(),"count",reply.products().size(),"summary",reply.text());
        }
        Object quote(List<Basket> baskets) {
            require(operation==Operation.COMPARE || operation==Operation.SELECT_ITEM,"INCOMPATIBLE_OPERATION");
            var checked=quotes.check(store,goal,baskets,candidates,deadline);
            var issued=new LinkedHashMap<String,ShoppingQuotes.Quoted>();
            for (var q:checked) {
                String ref=id.substring(0,8)+"/Q"+offers.size();
                offers.put(ref,q); issued.put(ref,q);
            }
            return Map.of("quotes",issued);
        }
        Guide.Result present(List<String> ids) {
            require(ids!=null && !ids.isEmpty() && ids.size()<=2 && new HashSet<>(ids).size()==ids.size(),"INVALID_RESULTS");
            if (ids.size()==1 && lists.containsKey(ids.getFirst())) return lists.get(ids.getFirst());
            var checked=ids.stream().map(offers::get).toList();
            require(checked.stream().allMatch(Objects::nonNull),"UNKNOWN_QUOTE");
            require(checked.getFirst().eligible() || offers.values().stream().noneMatch(ShoppingQuotes.Quoted::eligible),"PRESENT_FEASIBLE_FIRST");
            var lines=new ArrayList<String>();
            for (var q:checked) lines.add((q.eligible()?"可选方案：":"核验说明：")+q.description());
            if (checked.size()==2 && checked.stream().allMatch(q->q.total()!=null))
                lines.add("两种买法相差 "+checked.getFirst().total().subtract(checked.getLast().total()).abs().toPlainString()+" 元。");
            return new Guide.Result(goal.filter(),Guide.Reply.message("basket_comparison",String.join(" ",lines)));
        }
        void clarify(String reason) {
            var f=goal.filter();
            require(reason!=null,"INVALID_CLARIFICATION");
            String prompt=switch(reason) {
                case "AMBIGUOUS_SELECTION" -> operation==Operation.SELECT_ITEM && reference.ambiguous() && !context.displayedSkus().isEmpty()
                    ? "请确认当前列表中的第几款，共 "+context.displayedSkus().size()+" 款。" : null;
                case "BUDGET_SCOPE" -> f.pendingBudget()!=null ? "请确认这是整单预算还是每包上限？" : null;
                case "MISSING_QUANTITY" -> f.quantity()==null ? "想买几包？" : null;
                case "MISSING_SIZE" -> f.size()==null ? "需要什么尺码？" : null;
                case "BRAND_CONSENT" -> !f.brands().isEmpty() && (goal.state().mix()==ShoppingState.Consent.UNKNOWN ||
                    goal.state().substitute()==ShoppingState.Consent.UNKNOWN) ? "可以整单换牌，还是保留一包原款与另一品牌混搭？" : null;
                default -> null;
            };
            require(prompt!=null,"INVALID_CLARIFICATION");
            require(!reason.equals(goal.state().pending()) || !f.equals(context.conditions()) ||
                !context.displayedSkus().equals(goal.state().pendingSkus()),"NO_PROGRESS");
            pending=reason;
            terminal=new Guide.Result(f,Guide.Reply.message("clarify",prompt));
        }
        Guide.Result fallback(String why) {
            if (mode.isPaused(store.id())) return stopped("stock_manual",StoreStockMode.MANUAL_MESSAGE);
            if (!offers.isEmpty()) {
                var ids=offers.entrySet().stream().sorted(Comparator.comparing(e->!e.getValue().eligible())).limit(2).map(Map.Entry::getKey).toList();
                return delivered(present(ids),"executor",why);
            }
            if (!lists.isEmpty()) return delivered(lists.values().stream().reduce((a,b)->b).orElseThrow(),"executor",why);
            return why.equals("STOCK_UNKNOWN") ? stopped("stock_unavailable","本轮库存待核实，请稍后重查。") :
                stopped("planning_limit","本轮商品核验未完成，请重试。");
        }
        Guide.Result stopped(String type,String message) {
            return delivered(new Guide.Result(context.conditions(),Guide.Reply.message(type,message),true),"executor",type);
        }
        Guide.Result delivered(Guide.Result result,String actor,String why) {
            event(actor,"end",Map.of("reason",why,"calls",calls,"tools",tools));
            var r=result.reply();
            visibleTrace.addAll(r.trace());
            visibleTrace.add(("model".equals(actor)?"模型呈现":"执行器收束")+" · "+why+" · "+id);
            var reply=new Guide.Reply(r.type(),r.text(),r.products(),r.citations(),r.quantity(),r.totals(),
                List.copyOf(visibleTrace),r.quotes(),r.policyText(),r.reviewDraft(),r.basketQuote());
            var memory=goal.state().end(Objects.toString(operation,""),pending,context.displayedSkus());
            return new Guide.Result(result.filter(),reply,result.preserveContext(),null,memory);
        }
    }
}
