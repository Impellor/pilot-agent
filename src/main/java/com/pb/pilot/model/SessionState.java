package com.pb.pilot.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话状态，即设计文档里的 slot 容器，也是检查点序列化的对象。
 *
 * <p>设计取舍：它是可变对象，而不是不可变 record。因为每个节点都要改 stage / slots，
 * 不可变写法会让节点代码充满复制构造，反而看不清流程。状态只被 {@code SessionGraph}
 * 单线程修改（会话级互斥锁保证），可变是安全的。
 */
public class SessionState {

    public String sessionId;
    public String customerId;

    public Stage stage = Stage.S0_IDENTIFY;
    public Scene scene = Scene.UNKNOWN;

    /** 客户已开通产品，S0 从客户画像拉取后缓存，避免每个节点重复调工具 */
    public Set<String> products = new LinkedHashSet<>();

    /** 节点之间传递的中间结论：额度、缺口产品、报错码等 */
    public Map<String, String> slots = new LinkedHashMap<>();

    public int turns;
    public int sceneLoops;

    /** 待确认的写操作（建工单），为 null 表示没有待确认动作 */
    public String pendingConfirm;

    public List<Turn> history = new ArrayList<>();

    /** 检查点写入时间，用于过期判定与审计 */
    public Instant checkpointAt;

    public boolean closed;

    public record Turn(String role, String text, Stage stage, Instant at) {
    }

    public void remember(String role, String text) {
        history.add(new Turn(role, text, stage, Instant.now()));
        // 只留最近 20 轮，检查点不宜无限膨胀
        if (history.size() > 20) {
            history = new ArrayList<>(history.subList(history.size() - 20, history.size()));
        }
    }
}
