package com.pb.pilot.graph;

import com.pb.pilot.model.Citation;
import com.pb.pilot.model.MaterialItem;
import com.pb.pilot.model.TransferInfo;

import java.util.List;

/**
 * 状态机一次执行的产物，由 ChatService 组装成对外的 ChatReply。
 * 分开是为了让状态机不关心免责声明、会话 ID 这类接入层的事。
 */
public record ReplyDraft(
        String text,
        List<Citation> citations,
        List<MaterialItem> checklist,
        TransferInfo transfer,
        String askConfirm,
        boolean knowledgeMiss
) {
}
