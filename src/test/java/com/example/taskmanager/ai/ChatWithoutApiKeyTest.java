package com.example.taskmanager.ai;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Threat #41: without an API key the prompt (the caller's task text) is never sent to OpenAI. */
class ChatWithoutApiKeyTest {

    @SuppressWarnings("unchecked")
    private final ObjectProvider<ChatClient.Builder> builders = mock(ObjectProvider.class);

    @Test
    void blankKeyNeverBuildsOrCallsTheChatClient() {
        for (String key : new String[]{"", "  ", null}) {
            ResilientChatClient client = new ResilientChatClient(builders, key);
            assertThat(client.isConfigured()).isFalse();
            assertThat(client.generate("system", "task text")).isEqualTo(ResilientChatClient.UNAVAILABLE_MESSAGE);
        }
        verifyNoInteractions(builders);
    }

    @Test
    void configuredKeySendsThePrompt() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        ChatClient chat = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(builders.getIfAvailable()).thenReturn(builder);
        when(builder.build()).thenReturn(chat);
        when(chat.prompt().system("system").user("task text").call().content()).thenReturn("answer");

        ResilientChatClient client = new ResilientChatClient(builders, "sk-test");
        assertThat(client.isConfigured()).isTrue();
        assertThat(client.generate("system", "task text")).isEqualTo("answer");
        verify(builder).build();
    }
}
