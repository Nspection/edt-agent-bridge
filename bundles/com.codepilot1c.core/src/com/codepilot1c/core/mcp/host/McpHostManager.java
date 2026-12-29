package com.codepilot1c.core.mcp.host;

import com.codepilot1c.core.logging.VibeLogger;

/**
 * Singleton manager for MCP host lifecycle.
 */
public class McpHostManager {

    private static final VibeLogger.CategoryLogger LOG = VibeLogger.forClass(McpHostManager.class);

    private static McpHostManager instance;

    private IMcpHostServer server;

    public static synchronized McpHostManager getInstance() {
        if (instance == null) {
            instance = new McpHostManager();
        }
        return instance;
    }

    public synchronized void startIfEnabled() {
        startIfEnabledLocked();
    }

    /**
     * Starts a loopback HTTP host for one explicit application invocation.
     * Closing the lease cannot stop a replacement server or call manager-wide shutdown.
     */
    public synchronized ApplicationHostLease startForApplication(int port) {
        if (server != null) {
            throw new IllegalStateException("This process already owns an MCP host"); //$NON-NLS-1$
        }
        McpHostConfig config = McpHostConfigStore.getInstance().load();
        config.setEnabled(true);
        config.setHttpEnabled(true);
        config.setBindAddress("127.0.0.1"); //$NON-NLS-1$
        config.setPort(port);
        return new ApplicationHostLease(this, startLocked(config));
    }

    public synchronized void restart() {
        stopAll();
        startIfEnabled();
    }

    public synchronized void stopAll() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    public synchronized boolean isRunning() {
        return server != null && server.isRunning();
    }

    public synchronized IMcpHostServer getServer() {
        return server;
    }

    private IMcpHostServer startIfEnabledLocked() {
        return startLocked(McpHostConfigStore.getInstance().load());
    }

    private IMcpHostServer startLocked(McpHostConfig cfg) {
        if (!cfg.isEnabled()) {
            LOG.info("MCP host is disabled by preference"); //$NON-NLS-1$
            return null;
        }
        if (server == null) {
            server = new McpHostServer(cfg);
        }
        try {
            server.start();
        } catch (RuntimeException e) {
            IMcpHostServer failedServer = server;
            server = null;
            try {
                failedServer.stop();
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
        return server;
    }

    private synchronized void stopApplicationHost(ApplicationHostLease lease) {
        if (lease == null || lease.owner != this || lease.server == null || server != lease.server) {
            return;
        }
        server.stop();
        server = null;
    }

    /** A scoped stop handle for the host associated with one application invocation. */
    public static final class ApplicationHostLease implements AutoCloseable {

        private final McpHostManager owner;
        private final IMcpHostServer server;
        private boolean closed;

        private ApplicationHostLease(McpHostManager owner, IMcpHostServer server) {
            this.owner = owner;
            this.server = server;
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            owner.stopApplicationHost(this);
        }
    }
}
