package com.shaheer.apexstudio.utils.ai;

public final class AIConversationModeState {

    private AIConversationModeState() {}

    public static boolean canChooseMode(String conversationId) {
        return conversationId == null;
    }

    public static boolean agentModeForSend(String conversationId, String savedMode,
                                           boolean selectedBeforeFirstMessage) {
        if (canChooseMode(conversationId)) return selectedBeforeFirstMessage;
        return AIConversationStore.MODE_AGENT.equals(savedMode);
    }
}
