package com.shieldgate.gateway.privacy;

import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

@Component
public final class PrivacyAdvisor implements StreamAdvisor {
    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.deferContextual(context -> {
            var dictionary = context.<Pseudonyms>get(Pseudonyms.class);
            List<Message> masked = request.prompt().getInstructions().stream().<Message>map(message -> {
                String value = dictionary.mask(message.getText());
                if (message instanceof UserMessage) return new UserMessage(value);
                if (message instanceof AssistantMessage) return new AssistantMessage(value);
                throw new IllegalArgumentException("Unsupported message role");
            }).toList();
            var safeRequest = request.mutate().prompt(new Prompt(masked)).build();
            return chain.nextStream(safeRequest)
                    .map(part -> dictionary.accept(text(part.chatResponse())))
                    // Never flush an incomplete stream on cancellation or error.
                    .concatWith(Flux.defer(() -> Flux.just(dictionary.finish())))
                    .filter(text -> !text.isEmpty())
                    .map(text -> new ChatClientResponse(chunk(text), request.context()));
        });
    }

    static String text(ChatResponse response) {
        if (response == null || response.getResults() == null || response.getResults().isEmpty()) return "";
        Generation generation = response.getResult();
        if (generation == null || generation.getOutput() == null) return "";
        String text = generation.getOutput().getText();
        return text == null ? "" : text;
    }

    public static ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Override public String getName() { return "shieldgate-privacy"; }
    @Override public int getOrder() { return 0; }
}
