package com.pb.pilot.trace;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 一轮对话的完整轨迹。
 *
 * <p>为什么需要它：客户投诉「答得不准」时，失败可能发生在四处 —— 场景没识别对（S1）、
 * 检索没召回（知识层）、工具返回的额度不准（工具层）、护栏误拦。只看最终回复无从下手；
 * 有一份 trace 就能定位到具体是哪一层、哪个文档、哪个分数。
 *
 * <p>字段可变，理由与 SessionState 相同：它是一轮内被各层逐步填写的对象，
 * 不可变写法会让每个环节都在复制，反而看不出数据是怎么来的。
 */
public class TurnTrace {

    public String sessionId;
    public String customerId;
    public int turn;
    public String message;
    public String canonical;

    public String stageBefore;
    public String stageAfter;
    public String scene;
    public String sceneSource;

    public String route;
    public String routeReason;
    public String guardHit;
    public String transferTarget;
    public String transferReason;

    public final List<RetrievalHit> retrievals = new ArrayList<>();
    public final List<LlmCall> llmCalls = new ArrayList<>();
    public final List<String> tools = new ArrayList<>();

    /** 最终回答里有没有硬答：criticalMiss=true 表示关键结论缺少可信文档依据，已转人工 */
    public boolean criticalMiss;
    public int citationCount;
    public int checklistSize;
    public String replyPreview;

    /** 毫秒，保留三位小数：本机全内存链路常低于 1ms，取整会全变成 0，看不出差异 */
    public double elapsedMs;
    public String at = Instant.now().toString();

    public TurnTrace(String sessionId, String customerId, int turn, String message) {
        this.sessionId = sessionId;
        this.customerId = customerId;
        this.turn = turn;
        this.message = message;
    }

    public void addLlmCall(LlmCall call) {
        if (call != null) {
            llmCalls.add(call);
        }
    }

    public void addRetrieval(RetrievalHit hit) {
        if (hit != null) {
            retrievals.add(hit);
        }
    }

    public void addTool(String tool) {
        if (tool != null && !tools.contains(tool)) {
            tools.add(tool);
        }
    }

    /** 有没有走过模型：用来区分「这次是规则答的还是模型参与理解的」 */
    public boolean llmUsed() {
        return llmCalls.stream().anyMatch(LlmCall::ok);
    }
}
