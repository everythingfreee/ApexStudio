package com.shaheer.apexstudio.utils.ai;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class AIConversationRepository {

    public interface Callback<T> {
        void onSuccess(T result);
        void onError(Exception error);
    }

    public static final class MessageData {
        public final AIConversationStore.Message message;
        public final List<AIConversationStore.Attachment> attachments;

        public MessageData(AIConversationStore.Message message,
                           List<AIConversationStore.Attachment> attachments) {
            this.message = message;
            this.attachments = attachments == null
                    ? Collections.emptyList() : new ArrayList<>(attachments);
        }
    }

    public static final class ThreadData {
        public final AIConversationStore.Conversation conversation;
        public final List<AIConversationStore.Message> messages;
        public final List<AIConversationStore.Attachment> attachments;
        public final String agentTranscript;

        public ThreadData(AIConversationStore.Conversation conversation,
                          List<AIConversationStore.Message> messages) {
            this(conversation, messages, Collections.emptyList(), null);
        }

        public ThreadData(AIConversationStore.Conversation conversation,
                          List<AIConversationStore.Message> messages,
                          List<AIConversationStore.Attachment> attachments) {
            this(conversation, messages, attachments, null);
        }

        public ThreadData(AIConversationStore.Conversation conversation,
                          List<AIConversationStore.Message> messages,
                          List<AIConversationStore.Attachment> attachments,
                          String agentTranscript) {
            this.conversation = conversation;
            this.messages = messages;
            this.attachments = attachments == null
                    ? Collections.emptyList() : new ArrayList<>(attachments);
            this.agentTranscript = agentTranscript;
        }
    }

    private static volatile AIConversationRepository instance;

    private final AIConversationStore store;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "apex-ai-history");
        thread.setDaemon(true);
        return thread;
    });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private AIConversationRepository(Context context) {
        store = new AIConversationStore(context.getApplicationContext());
    }

    public static AIConversationRepository get(Context context) {
        if (context == null) throw new IllegalArgumentException("Application context is required.");
        AIConversationRepository current = instance;
        if (current != null) return current;
        synchronized (AIConversationRepository.class) {
            current = instance;
            if (current == null) {
                current = new AIConversationRepository(context);
                instance = current;
            }
        }
        return current;
    }

    public <T> void submit(Callable<T> operation, Callback<T> callback) {
        if (operation == null || callback == null) {
            throw new IllegalArgumentException("A history operation and callback are required.");
        }
        executor.execute(() -> {
            try {
                T result = operation.call();
                mainHandler.post(() -> callback.onSuccess(result));
            } catch (Exception exception) {
                mainHandler.post(() -> callback.onError(exception));
            }
        });
    }

    public void listConversations(String query, int limit,
                                  Callback<List<AIConversationStore.Conversation>> callback) {
        submit(() -> store.listConversations(query, limit), callback);
    }

    public void loadConversation(String id, Callback<ThreadData> callback) {
        submit(() -> {
            AIConversationStore.Conversation conversation = store.getConversation(id);
            return conversation == null ? null : new ThreadData(conversation,
                    store.listMessages(id, 2000, 0), store.listAttachments(id),
                    store.loadAgentTranscript(id));
        }, callback);
    }

    public void createConversation(String title, String provider, String modelId, String modelName,
                                  String mode, String userMessage,
                                  Callback<ThreadData> callback) {
        createConversation(title, provider, modelId, modelName, mode, "", userMessage, callback);
    }

    public void createConversation(String title, String provider, String modelId, String modelName,
                                  String mode, String projectPath, String userMessage,
                                  Callback<ThreadData> callback) {
        createConversation(title, provider, modelId, modelName, mode, projectPath,
                userMessage, Collections.emptyList(), callback);
    }

    public void createConversation(String title, String provider, String modelId, String modelName,
                                  String mode, String projectPath, String userMessage,
                                  List<AIConversationStore.AttachmentDraft> drafts,
                                  Callback<ThreadData> callback) {
        submit(() -> {
            long now = System.currentTimeMillis();
            AIConversationStore.Conversation conversation = store.createConversation(title,
                    provider, modelId, modelName, mode, projectPath, now);
            if (userMessage != null) {
                AIConversationStore.Message message = store.addMessage(conversation.id, "user", userMessage,
                        AIConversationStore.STATE_COMPLETE, null, now);
                store.addAttachments(message.id, drafts, now);
                conversation = store.getConversation(conversation.id);
            }
            return new ThreadData(conversation,
                    store.listMessages(conversation.id, 2000, 0),
                    store.listAttachments(conversation.id));
        }, callback);
    }

    public void addMessageWithAttachments(String conversationId, String role, String content,
                                          String state, String error,
                                          List<AIConversationStore.AttachmentDraft> drafts,
                                          Callback<MessageData> callback) {
        submit(() -> {
            long now = System.currentTimeMillis();
            AIConversationStore.Message message = store.addMessage(conversationId, role, content,
                    state, error, now);
            return new MessageData(message, store.addAttachments(message.id, drafts, now));
        }, callback);
    }

    public void addAttachments(String messageId, List<AIConversationStore.AttachmentDraft> drafts,
                               Callback<List<AIConversationStore.Attachment>> callback) {
        submit(() -> store.addAttachments(messageId, drafts, System.currentTimeMillis()), callback);
    }

    public void addMessage(String conversationId, String role, String content, String state,
                           String error, Callback<AIConversationStore.Message> callback) {
        submit(() -> store.addMessage(conversationId, role, content, state, error,
                System.currentTimeMillis()), callback);
    }

    public void updateMessage(String messageId, String content, String state, String error,
                              Callback<Void> callback) {
        submit(() -> {
            store.updateMessage(messageId, content, state, error, System.currentTimeMillis());
            return null;
        }, callback);
    }

    public void saveAgentTranscript(String conversationId, String transcript,
                                    Callback<Void> callback) {
        submit(() -> {
            store.saveAgentTranscript(conversationId, transcript, System.currentTimeMillis());
            return null;
        }, callback);
    }

    public void deleteMessagesAfter(String conversationId, long position, Callback<Void> callback) {
        submit(() -> {
            store.deleteMessagesAfter(conversationId, position);
            return null;
        }, callback);
    }

    public void renameConversation(String id, String title, Callback<Void> callback) {
        submit(() -> {
            store.renameConversation(id, title, System.currentTimeMillis());
            return null;
        }, callback);
    }

    public void deleteConversation(String id, Callback<Void> callback) {
        submit(() -> {
            store.deleteConversation(id);
            return null;
        }, callback);
    }

    public void deleteAllConversations(Callback<Void> callback) {
        submit(() -> {
            store.deleteAllConversations();
            return null;
        }, callback);
    }

    public void markInterruptedMessages(String id, Callback<Void> callback) {
        submit(() -> {
            store.markInterruptedMessages(id);
            return null;
        }, callback);
    }
}
