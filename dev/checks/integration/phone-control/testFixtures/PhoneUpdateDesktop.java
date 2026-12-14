package com.mindtravel.reduction.checks.phonecontrol;

import com.mindtravel.reduction.app.desktophost.http.DesktopUpdateRoutes;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.ArrayList;

/** Bind the actual desktop route to an ephemeral loopback port, never to a personal library. */
public final class PhoneUpdateDesktop implements AutoCloseable {
    private final HttpServer server;
    private final List<String> requests = new ArrayList<>();

    public PhoneUpdateDesktop(File root, String host) throws IOException {
        server = HttpServer.create(new InetSocketAddress(host, 0), 0);
        DesktopUpdateRoutes routes = new DesktopUpdateRoutes(root, port(), "beta");
        server.createContext("/", exchange -> {
            // curl can exit as soon as the last byte is written, before the handler returns.
            synchronized (this) {
                try {
                    if (!routes.handle(exchange, port())) exchange.sendResponseHeaders(404, -1);
                    String range = exchange.getRequestHeaders().getFirst("Range");
                    requests.add(exchange.getResponseCode() + " " + exchange.getRequestURI() +
                            (range == null ? "" : " " + range));
                } finally {
                    exchange.close();
                }
            }
        });
        server.start();
    }

    public synchronized List<String> getRequests() { return List.copyOf(requests); }
    public int port() { return server.getAddress().getPort(); }
    public void close() { server.stop(0); }
}
