package com.msgrelay;

import com.msgrelay.server.RelayConfig;
import com.msgrelay.server.RelayServer;

public final class Main {

    public static void main(String[] args) throws Exception {
        RelayConfig config = new RelayConfig();
        int port = args.length > 0 ? Integer.parseInt(args[0]) : config.port();
        RelayServer server = new RelayServer(port, config);
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
        server.start();
    }
}
