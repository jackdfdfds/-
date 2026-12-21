package com.shieldgate.gateway.privacy;

import java.util.List;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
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
            String masked = dictionary.mask(request.prompt().getUserMessage().getText());
            var safeRequest = request.mutate().prompt(new Prompt(masked)).build();
            return chain.nextStream(safeRequest)
                    .map(part -> dictionary.accept(part.chatResponse().getResult().getOutput().getText()))
                    // Never flush an incomplete stream on cancellation or error.
                    .concatWith(Flux.defer(() -> Flux.just(dictionary.finish())))
                    .filter(text -> !text.isEmpty())
                    .map(text -> new ChatClientResponse(chunk(text), request.context()));
        });
    }

    public static ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Override public String getName() { return "shieldgate-privacy"; }
    @Override public int getOrder() { return 0; }
}
