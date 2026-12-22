package com.shieldgate.gateway.error;

import java.util.regex.Pattern;

import com.shieldgate.gateway.filter.RequestTracingGlobalFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.webflux.autoconfigure.error.DefaultErrorWebExceptionHandler;
import org.springframework.boot.webflux.error.ErrorAttributes;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.result.view.ViewResolver;
import org.springframework.web.server.ServerWebExchange;

@Component
@Order(-1)
public class SanitizedErrorWebExceptionHandler extends DefaultErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(SanitizedErrorWebExceptionHandler.class);
    private static final Pattern URI_PARAM_PATTERN = Pattern.compile("[?;][^\\s\"'\\])]*");

    public SanitizedErrorWebExceptionHandler(
            ErrorAttributes errorAttributes,
            WebProperties webProperties,
            ObjectProvider<ViewResolver> viewResolvers,
            ServerCodecConfigurer serverCodecConfigurer,
            ApplicationContext applicationContext) {
        super(errorAttributes, webProperties.getResources(), webProperties.getError(), applicationContext);
        setViewResolvers(viewResolvers.orderedStream().toList());
        setMessageWriters(serverCodecConfigurer.getWriters());
        setMessageReaders(serverCodecConfigurer.getReaders());
    }

    @Override
    protected void logError(ServerRequest request, ServerResponse response, Throwable throwable) {
        ServerWebExchange exchange = request.exchange();
        String requestId = exchange.getAttribute(RequestTracingGlobalFilter.REQUEST_ID_ATTRIBUTE);
        if (!StringUtils.hasText(requestId)) {
            requestId = exchange.getRequest().getId();
        }
        String routeId = RequestTracingGlobalFilter.resolveRouteId(exchange);
        String path = RequestTracingGlobalFilter.resolveSafePath(exchange, routeId);
        String method = request.method().name();
        int status = response.statusCode().value();

        String errorType = throwable != null ? throwable.getClass().getName() : "unknown";
        Throwable rootCause = findRootCause(throwable);
        String rootCauseType = rootCause != null ? rootCause.getClass().getName() : "unknown";
        String detail = request.path().startsWith("/v1/chat/") ? "managed"
                : sanitizeMessage(throwable != null ? throwable.getMessage() : null);

        // Intentionally avoid logging raw ServerRequest URI and Reactor OnAssemblyException checkpoints
        // because both can embed client query strings and matrix parameters.
        if (response.statusCode().is5xxServerError()) {
            log.error("gateway.request.error requestId={} routeId={} method={} path={} status={} errorType={} rootCause={} detail={}",
                    requestId, routeId, method, path, status, errorType, rootCauseType, detail);
        } else if (log.isDebugEnabled()) {
            log.debug("gateway.request.error requestId={} routeId={} method={} path={} status={} errorType={} rootCause={} detail={}",
                    requestId, routeId, method, path, status, errorType, rootCauseType, detail);
        }
    }

    private static Throwable findRootCause(Throwable throwable) {
        if (throwable == null) {
            return null;
        }
        Throwable current = throwable;
        int depth = 0;
        while (current.getCause() != null && current.getCause() != current && depth < 16) {
            current = current.getCause();
            depth++;
        }
        return current;
    }

    private static String sanitizeMessage(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "none";
        }
        String singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return URI_PARAM_PATTERN.matcher(singleLine).replaceAll("");
    }
}
