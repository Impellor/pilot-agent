package com.pb.pilot.trace;

/**
 * 轨迹的出口。记录器负责把这一轮填完整，出口负责把它送到哪儿去。
 *
 * <p>拆成接口的理由：本地开发不该被 Langfuse 的账号挡住，生产又必须有集中查询与成本聚合。
 * 两者共用同一个数据结构，换出口只是换实现，不动采集逻辑。
 */
public interface TraceSink {

    /** 收一轮轨迹。实现必须是非阻塞的：不能因为观测链路挂了把对话拖慢 */
    void accept(TurnTrace trace);

    /** 主动把缓冲区推出去，用于测试与停机前收尾 */
    default void flush() {
    }

    String kind();

    /** 一条给运维看的状态：开没开、推了多少、丢了多少、最后一次错在哪 */
    Status status();

    record Status(boolean enabled, String kind, long accepted, long sent, long dropped,
                  long failedBatches, String lastError, String lastFlushAt) {
    }
}
