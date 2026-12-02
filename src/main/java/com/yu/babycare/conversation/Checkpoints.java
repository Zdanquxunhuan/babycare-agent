package com.yu.babycare.conversation;

import com.yu.babycare.agent.Guide;
import com.yu.babycare.agent.LanguageModel.Context;
import com.yu.babycare.auth.StoreSecurity;
import com.yu.babycare.catalog.Catalog.Filter;
import com.yu.babycare.conversation.Conversations.Input;
import com.yu.babycare.conversation.Conversations.Turn;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * 每个导购在每家门店只保留一个当前任务 / One current task per guide and store.
 *
 * <p>检查点保存“下一轮要继承的条件”，历史轮次只作为展示记录。模型永远只看到 {@link Context}；
 * 已经从检查点恢复的价格、候选和模型消息都不再可信，下一轮必须重新查。
 * The checkpoint stores the conditions the next turn inherits; previous turns are display history.
 * The model only ever sees {@link Context}; prices, candidates and model messages restored from a
 * checkpoint are not trustworthy and must be re-read next turn.
 */
@Service
class Checkpoints {
    /** 当前账号与门店；所有读写都按这一对隔离 / Current account and store; all reads and writes are scoped to this pair. */
    record Owner(String guide, StoreSecurity.Store store) {}
    /** 打开对话时返回的快照 / Snapshot returned when opening a conversation. */
    record Snapshot(UUID id, int version, List<Turn> turns) {}
    /** 一次处理租约；token 为 null 表示这是一次已提交的幂等重放 / A processing lease; a null token means an idempotent replay of a committed turn. */
    record Claim(UUID token, Context context) {}
    /** 数据库行的内部视图 / Internal view of one database row. */
    private record Row(String id, int version, Context context, long expires, long claimUntil) {}
    /** 单轮处理占用时间；进程崩溃后最多等这么久即可重新接手 / Processing lease; after a crash another worker may take over after this long. */
    private static final long CLAIM_MILLIS = Duration.ofMinutes(3).toMillis();
    /** JDBC 访问 / JDBC access. */
    private final JdbcTemplate db;
    /** 上下文与回复的 JSON 编解码 / JSON codec for contexts and replies. */
    private final ObjectMapper json;
    /** 角色与门店校验 / role and store checks. */
    private final StoreSecurity security;
    /** 检查点有效期，默认 24 小时 / checkpoint TTL, 24h by default. */
    private final long ttl;

    /**
     * 构造器：读取检查点有效期并做一次正数校验 / Constructor: read the TTL and validate it is positive.
     *
     * @param db       JDBC 访问 / JDBC access
     * @param json     上下文与回复的 JSON 编解码 / JSON codec
     * @param security 角色与门店校验 / role and store checks
     * @param ttl      检查点有效期 / checkpoint time-to-live
     */
    Checkpoints(JdbcTemplate db, ObjectMapper json, StoreSecurity security,
                @Value("${babycare.checkpoint.ttl:24h}") Duration ttl) {
        this.db = db;
        this.json = json;
        this.security = security;
        this.ttl = ttl.toMillis();
        if (this.ttl <= 0) throw new IllegalArgumentException("Checkpoint TTL must be positive");
    }

    /** 校验当前账号是导购并取出其门店 / Ensure the account is a guide and return its store. */
    Owner owner(Authentication auth) {
        if (!security.hasCurrentRole(auth, "ROLE_GUIDE")) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return new Owner(auth.getName(), StoreSecurity.store(auth));
    }

    /**
     * 打开当前任务；fresh=true 时替换旧任务 / Open the current task; fresh=true replaces it.
     *
     * <p>同一导购同一门店只有一行检查点。这里用数据库唯一约束 + FOR UPDATE 串行化，
     * 避免两个窗口同时“新建对话”时互相覆盖。
     * There is one checkpoint row per guide and store. A unique constraint plus FOR UPDATE
     * serializes concurrent "new conversation" requests so two windows cannot overwrite each other.
     */
    @Transactional
    public Snapshot open(Owner owner, boolean fresh) {
        String id = UUID.randomUUID().toString();
        String initial = json.writeValueAsString(new Context(Filter.empty(),null));
        long now = System.currentTimeMillis();
        int inserted = db.update("""
            INSERT INTO bc_chat_checkpoint (guide_name,store_id,chat_id,version,context_json,expires_at)
            VALUES (?,?,?,0,?,?) ON CONFLICT DO NOTHING
            """,owner.guide(),owner.store().id(),id,initial,now+ttl);
        Row row = lock(owner);
        if (inserted == 0 && (fresh || row.expires() <= System.currentTimeMillis())) {
            db.update("DELETE FROM bc_chat_turn WHERE chat_id=?",row.id());
            db.update("""
                UPDATE bc_chat_checkpoint SET chat_id=?,version=0,context_json=?,expires_at=?,claim_token=NULL,claim_until=NULL
                WHERE chat_id=?
                """,id,initial,System.currentTimeMillis()+ttl,row.id());
            return new Snapshot(UUID.fromString(id),0,List.of());
        }
        return snapshot(row);
    }

    /** 锁住当前门店的检查点行，读到最新版本 / Lock the store's checkpoint row and read the latest version. */
    private Row lock(Owner owner) {
        return db.query("""
            SELECT chat_id,version,context_json,expires_at,claim_until FROM bc_chat_checkpoint
            WHERE guide_name=? AND store_id=? FOR UPDATE
            """,(r,n) -> new Row(r.getString(1),r.getInt(2),json.readValue(r.getString(3),Context.class),
                r.getLong(4),r.getLong(5)),owner.guide(),owner.store().id()).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** 校验传入的会话 id 仍是当前任务且未过期 / Ensure the given conversation id is still current and not expired. */
    private Row active(Owner owner, UUID id) {
        Row row = lock(owner);
        if (!row.id().equals(id.toString()) || row.expires() <= System.currentTimeMillis())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"任务已过期或已被替换");
        return row;
    }

    /** 按版本顺序读出历史轮次 / Read historical turns ordered by version. */
    private Snapshot snapshot(Row row) {
        var turns = db.query("""
            SELECT message_id,question,reply_json FROM bc_chat_turn WHERE chat_id=? ORDER BY version
            """,(r,n) -> new Turn(UUID.fromString(r.getString(1)),r.getString(2),
                json.readValue(r.getString(3),Guide.Reply.class)),row.id());
        return new Snapshot(UUID.fromString(row.id()),row.version(),turns);
    }

    /** 只读打开：读取当前任务快照 / Read-only open: return the current task snapshot. */
    @Transactional
    public Snapshot read(Owner owner, UUID id) {
        return snapshot(active(owner,id));
    }

    /**
     * 申请一轮处理租约 / Claim a processing lease for one turn.
     *
     * <p>四道闸门：同一 messageId 已提交则幂等返回；版本号必须一致；租约未过期；
     * 版本未到上限。通过后写 3 分钟租约，其他窗口在此期间只能收到冲突。
     * A null token means a committed replay. Four gates: an already committed messageId replays
     * idempotently; the version must match; the lease must be free; and the version must be below
     * the cap. On success it writes a 3-minute lease; other windows get a conflict meanwhile.
     */
    @Transactional
    public Claim claim(Owner owner, UUID id, Input input) {
        Row row = active(owner,id);
        var previous = db.queryForList("SELECT question FROM bc_chat_turn WHERE chat_id=? AND message_id=?",
            String.class,row.id(),input.messageId().toString());
        if (!previous.isEmpty()) {
            if (!previous.getFirst().equals(input.text())) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return new Claim(null,null);
        }
        if (row.version()!=input.version()) throw new ResponseStatusException(HttpStatus.CONFLICT,"对话已更新");
        long now = System.currentTimeMillis();
        if (row.claimUntil()>now) throw new ResponseStatusException(HttpStatus.CONFLICT,"本轮正在处理，请稍后重试");
        if (row.version()>=100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请新建对话");
        UUID token = UUID.randomUUID();
        db.update("UPDATE bc_chat_checkpoint SET claim_token=?,claim_until=? WHERE chat_id=?",
            token.toString(),now+CLAIM_MILLIS,row.id());
        return new Claim(token,row.context());
    }

    /**
     * 提交一轮结果并推进版本 / Commit one turn's result and advance the version.
     *
     * <p>只有持有租约、版本一致且未过期的请求才能写成功；写完后释放租约、续期检查点，
     * 并把本轮回复追加到历史。{@code preserveContext} 为 true 时保留旧上下文，
     * 用于越权等不应覆盖任务的回复。
     * Only a request holding the matching lease, version and unexpired checkpoint may commit. It
     * releases the lease, renews the checkpoint and appends the reply to history. When
     * {@code preserveContext} is true the old context is kept, e.g. for access-denied replies.
     */
    @Transactional
    public void finish(Owner owner, UUID id, Input input, Claim claim, Guide.Result result) {
        var reply = result.reply();
        var displayed = claim.context().displayedSkus();
        if (result.filter().selectedSku() == null && (reply.type().equals("products") || reply.type().equals("empty")))
            displayed = reply.products().stream().map(product -> product.sku()).toList();
        var draft = reply.reviewDraft();
        String reviewQuestion = draft == null ? null : draft.originalQuestion()+" / "+draft.request();
        var context = new Context(result.filter(),reply.type().equals("clarify") ? reply.text() : null,result.basket()!=null ? List.of() : displayed,reviewQuestion,result.basket(),result.shopping());
        long now = System.currentTimeMillis();
        int updated = db.update("""
            UPDATE bc_chat_checkpoint SET version=version+1,
                context_json=CASE WHEN ? THEN context_json ELSE ? END,expires_at=?,claim_token=NULL,claim_until=NULL
            WHERE guide_name=? AND store_id=? AND chat_id=? AND version=? AND claim_token=? AND expires_at>?
            """,(reply.type().equals("access_denied") || result.preserveContext()),json.writeValueAsString(context),now+ttl,owner.guide(),owner.store().id(),id.toString(),
            input.version(),claim.token().toString(),now);
        if (updated != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,"任务已更新或已过期，请刷新");
        db.update("INSERT INTO bc_chat_turn (chat_id,version,message_id,question,reply_json) VALUES (?,?,?,?,?)",
            id.toString(),input.version()+1,input.messageId().toString(),input.text(),json.writeValueAsString(reply));
    }

    /** 主动释放租约，让失败的请求可以立即重试 / Release the lease so a failed request can retry immediately. */
    public void release(UUID id, UUID token) {
        db.update("UPDATE bc_chat_checkpoint SET claim_token=NULL,claim_until=NULL WHERE chat_id=? AND claim_token=?",
            id.toString(),token.toString());
    }
}
