package de.jkueck.gateway;

import de.jkueck.gateway.monitor.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.regex.Pattern;

@Slf4j
@Component
@RequiredArgsConstructor
public class ValidationFilter implements GlobalFilter, Ordered {

    private static final Pattern ANNOUNCEMENT_PATH =
            Pattern.compile("^/api/v1/announcements/(?:next|[^/]+/finish)$");
    private static final String TENANT_HEADER = "X-Tenant";

    private final MonitorPathParser pathParser;
    private final ApiPathParser apiPathParser;

    private final SlugFormatValidator slugFormatValidator;

    private final TenantResolver tenantResolver;

    private final PathAuthorizationService pathAuthorizationService;

    private final VehicleParameterExtractor vehicleParameterExtractor;

    private final MonitorRequestRewriter requestRewriter;
    private final ApiRequestRewriter apiRequestRewriter;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {

        String path = exchange.getRequest().getURI().getPath();

        if (ANNOUNCEMENT_PATH.matcher(path).matches()) {
            return handleAnnouncement(exchange, chain);
        }

        Optional<MonitorPathMatch> monitorMatch = pathParser.parse(path);
        if (monitorMatch.isPresent()) {
            return handleMonitor(exchange, chain, monitorMatch.get());
        }

        Optional<MonitorPathMatch> apiMatch = apiPathParser.parse(path);
        if (apiMatch.isPresent()) {
            return handleApi(exchange, chain, apiMatch.get());
        }

        return reject(exchange, HttpStatus.UNAUTHORIZED);
    }

    private Mono<Void> handleAnnouncement(ServerWebExchange exchange, GatewayFilterChain chain) {
        String slug = exchange.getRequest().getHeaders().getFirst(TENANT_HEADER);
        if (slug == null || !slugFormatValidator.isValid(slug)) {
            return reject(exchange, HttpStatus.BAD_REQUEST);
        }

        Optional<String> tenant = tenantResolver.resolve(slug);
        if (tenant.isEmpty()) {
            log.warn("Invalid slug attempt: ip={}", exchange.getRequest().getRemoteAddress());
            return reject(exchange, HttpStatus.UNAUTHORIZED);
        }

        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(headers -> headers.set(TENANT_HEADER, tenant.get()))
                .build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    private Mono<Void> handleMonitor(ServerWebExchange exchange, GatewayFilterChain chain, MonitorPathMatch match) {

        String slug = match.slug();
        String rest = match.restPath();

        if (!slugFormatValidator.isValid(slug)) {
            return reject(exchange, HttpStatus.BAD_REQUEST);
        }

        Optional<String> tenantOpt = tenantResolver.resolve(slug);
        if (tenantOpt.isEmpty()) {
            log.warn("Invalid slug attempt: ip={}", exchange.getRequest().getRemoteAddress());
            return reject(exchange, HttpStatus.UNAUTHORIZED);
        }
        String tenant = tenantOpt.get();

        log.info("Request: tenant={} path={} ip={}", tenant, rest, exchange.getRequest().getRemoteAddress());

        if (!pathAuthorizationService.isAllowed(rest)) {
            log.warn("Blocked path attempt: tenant={} path={}", tenant, rest);
            return reject(exchange, HttpStatus.FORBIDDEN);
        }

        VehicleParameterExtractor.Result vehicleResult =
                vehicleParameterExtractor.extract(exchange.getRequest());

        if (vehicleResult.isInvalid()) {
            log.warn("Invalid vehicle parameter attempt: tenant={} ip={}",
                    tenant, exchange.getRequest().getRemoteAddress());
            return reject(exchange, HttpStatus.BAD_REQUEST);
        }

        vehicleResult.asOptional().ifPresent(v -> log.info("Vehicle assigned: tenant={} vehicle={}", tenant, v));

        ServerHttpRequest mutatedRequest = requestRewriter.rewrite(
                exchange.getRequest(), rest, tenant, vehicleResult.asOptional());

        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    private Mono<Void> handleApi(ServerWebExchange exchange, GatewayFilterChain chain, MonitorPathMatch match) {

        String slug = match.slug();
        String resource = match.restPath();

        if (!slugFormatValidator.isValid(slug)) {
            return reject(exchange, HttpStatus.BAD_REQUEST);
        }

        Optional<String> tenantOpt = tenantResolver.resolve(slug);
        if (tenantOpt.isEmpty()) {
            log.warn("Invalid slug attempt: ip={}", exchange.getRequest().getRemoteAddress());
            return reject(exchange, HttpStatus.UNAUTHORIZED);
        }
        String tenant = tenantOpt.get();

        log.info("Request: tenant={} path={} ip={}", tenant, resource, exchange.getRequest().getRemoteAddress());

        if (!pathAuthorizationService.isAllowed(resource)) {
            log.warn("Blocked path attempt: tenant={} path={}", tenant, resource);
            return reject(exchange, HttpStatus.FORBIDDEN);
        }

        ServerHttpRequest mutatedRequest = apiRequestRewriter.rewrite(exchange.getRequest(), resource, tenant);

        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    private Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }

    @Override
    public int getOrder() {
        return -1;
    }
}