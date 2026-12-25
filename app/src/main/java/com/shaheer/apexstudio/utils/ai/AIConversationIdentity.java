package com.shaheer.apexstudio.utils.ai;

import java.util.Locale;

public final class AIConversationIdentity {

    private AIConversationIdentity() {}

    public static String modelIdForSend(String providerId, String localModelId,
                                        String remoteModelId) {
        if (providerId != null
                && ProviderManager.Provider.LOCAL_LITERT.name().equalsIgnoreCase(
                providerId.trim())) {
            return normalizeModelId(localModelId);
        }
        return normalizeModelId(remoteModelId);
    }

    public static boolean matches(String savedProviderId, String savedModelId, String savedMode,
                                  String selectedProviderId, String selectedModelId,
                                  String selectedMode) {
        return normalizeProviderId(savedProviderId).equals(
                normalizeProviderId(selectedProviderId))
                && normalizeModelId(savedModelId).equals(normalizeModelId(selectedModelId))
                && normalizeMode(savedMode).equals(normalizeMode(selectedMode));
    }

    private static String normalizeProviderId(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String normalizeModelId(String value) {
        return value == null ? "" : value.trim();
    }

    private static String normalizeMode(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
