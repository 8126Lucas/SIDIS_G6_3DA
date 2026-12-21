package com.sidis.routeservice.Route.infrastructure.grpc;

import io.grpc.ForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Uma linha de log por chamada gRPC recebida (ticket #60), escrita dentro do span da chamada: no Loki, a
 * pesquisa por {@code trace_id} mostra também os serviços chamados por gRPC (o filtro HTTP não os vê).
 * Só regista o método, o status e a duração: nunca metadados (o token vai no header authorization).
 */
public class GrpcAccessLogInterceptor implements ServerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(GrpcAccessLogInterceptor.class);

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                 ServerCallHandler<ReqT, RespT> next) {
        long start = System.nanoTime();
        String method = call.getMethodDescriptor().getFullMethodName();
        ServerCall<ReqT, RespT> logged = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                log.info("gRPC {} -> {} ({} ms)", method, status.getCode(), (System.nanoTime() - start) / 1_000_000);
                super.close(status, trailers);
            }
        };
        return next.startCall(logged, headers);
    }
}
