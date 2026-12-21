/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.jackrabbit.oak.segment.consensus.server;

import java.io.File;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Paths;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronConsensusEngine;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcScheduler;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.file.InvalidFileStoreVersionException;
import org.apache.jackrabbit.oak.segment.http.server.SegmentHttpServer;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Distributed validator server for the global Blockchain AEM repository.
 * 
 * <p><strong>DISTRIBUTED ARCHITECTURE:</strong>
 * This server is designed for distributed deployment across multiple machines,
 * networks, and data centers. Validators form a distributed consensus network
 * using Aeron Cluster Raft, communicating via UDP/IP across network boundaries.
 * The system is NOT confined to localhost or single-machine deployments.
 * 
 * <p>This server hosts the read-only global segment store that contains
 * all wallet-owned content at /oak-chain/content/<wallet-uuid>/*
 * 
 * <p>Other AEM instances (Sling authors) connect to validator servers via HTTP
 * and mount the content as a read-only Composite NodeStore mount.
 * 
 * <p><strong>Configuration:</strong> every setting is an OSGi configuration, read from
 * {@code <PID>.cfg.json} files of the {@code --config} directory (default {@code <store>/config}); see
 * {@link ValidatorConfiguration}. For example, validator 0 of three:
 * <pre>
 * # config/org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig.cfg.json
 * {
 *   "enabled": true,
 *   "nodeId": 0,
 *   "hostnames": ["validator-0.us-east.example.com", "validator-1.eu-west.example.com",
 *                 "validator-2.ap-south.example.com"],
 *   "selfUrl": "http://validator-0.us-east.example.com:8090",
 *   "peerUrls": ["http://validator-1.eu-west.example.com:8090", "http://validator-2.ap-south.example.com:8090"]
 * }
 *
 * java -jar oak-segment-consensus.jar --port 8090 --store /var/oak-chain/segmentstore --config config
 * </pre>
 *
 * <p><strong>Network Requirements:</strong>
 * <ul>
 *   <li>UDP/IP connectivity between validators (Aeron Cluster)</li>
 *   <li>HTTP endpoints accessible to Sling authors (segment serving)</li>
 *   <li>Peer URLs can be IP addresses, hostnames, or public URLs</li>
 *   <li>No localhost assumptions - fully distributed</li>
 * </ul>
 */
public class GlobalStoreServer {
    
    private final int port;
    private final String storeDirectory;
    private final Logger log;
    private volatile boolean running = false;
    private FileStore fileStore;
    private NodeStore nodeStore;
    private Closeable readViewResources;
    private org.apache.jackrabbit.oak.spi.blob.BlobStore blobStore;
    private SegmentHttpServer httpServer;
    private RevisionGcScheduler revisionGc;
    private org.apache.jackrabbit.oak.segment.consensus.security.EthereumWallet wallet;
    private org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterService aeronClusterService;
    private GlobalStoreServerComponentFactory componentFactory;
    private org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterLauncher aeronClusterLauncher;
    private final WalletStartupCoordinator walletStartupCoordinator = new WalletStartupCoordinator();
    private final StartupPreflightCoordinator startupPreflightCoordinator = new StartupPreflightCoordinator();
    private final GenesisStartupCoordinator genesisStartupCoordinator = new GenesisStartupCoordinator();
    private final ServerInfrastructureInitializer serverInfrastructureInitializer = new ServerInfrastructureInitializer();
    private final ServerActivationCoordinator serverActivationCoordinator = new ServerActivationCoordinator();

    public GlobalStoreServer(int port, String storeDirectory) {
        this.port = port;
        this.storeDirectory = storeDirectory;
        this.log = LoggerFactory.getLogger(GlobalStoreServer.class);
    }

    public void setAeronClusterService(org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterService service) {
        this.aeronClusterService = service;
    }

    public void setComponentFactory(GlobalStoreServerComponentFactory componentFactory) {
        this.componentFactory = componentFactory;
    }

    private GlobalStoreServerComponentFactory components() {
        return componentFactory != null ? componentFactory : DefaultGlobalStoreServerComponentFactory.INSTANCE;
    }
    
    /**
     * Start the global store server.
     */
    public void start() throws IOException {
        startRuntime();
        awaitStop();
    }

    /**
     * Start runtime components without blocking the calling thread.
     */
    protected void startRuntime() throws IOException {
        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        // ETHEREUM WALLETS (ADR 046)
        // - Node wallet: This validator's identity (signing, consensus)
        // - Cluster wallet: Payment destination (read-only awareness)
        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        
        // Preflight first: a refused configuration leaves no store directory, keystore or loaded key behind.
        File storeDir = startupPreflightCoordinator.prepare(storeDirectory);

        WalletStartupCoordinator.StartupResult walletStartup =
            walletStartupCoordinator.initialize(storeDirectory, components());
        this.wallet = walletStartup.wallet();
        final String finalClusterWallet = walletStartup.clusterWalletAddress();
        
        // Initialize Oak FileStore
        log.info("Initializing Oak FileStore...");
        try {
            
            // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
            // BOOTSTRAP ARCHITECTURE: Genesis via Aeron Consensus
            // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
            // PROBLEM: Oak's fileStore.build() automatically creates local genesis
            //          When 3 validators start simultaneously, each creates
            //          slightly different genesis (due to timing/threading)
            //          → Divergent DAGs from T0!
            //
            // SOLUTION: Aeron leader creates canonical genesis via consensus
            //   1. All validators call fileStore.build() → creates local genesis
            //   2. Aeron cluster forms and elects leader (requires quorum)
            //   3. Leader creates /oak-chain structure via consensus
            //   4. Followers receive leader's genesis write
            //   5. Result: All HEADs converge to leader's genesis
            //
            // KNOWN TRADE-OFF: Followers have 1-2 extra journal entries
            //   (their local genesis + leader's consensus genesis)
            //   These are harmless and get cleaned up by:
            //   - First Aeron snapshot (overwrites entire FileStore)
            //   - Normal garbage collection
            //
            // FUTURE: Could be eliminated by modifying Oak core to support
            //         "deferred genesis" mode, but out of scope for POC.
            
            ServerInfrastructureInitializer.InitializationResult infrastructure =
                serverInfrastructureInitializer.initialize(
                    storeDir,
                    port,
                    currentAeronConfig(),
                    components()
                );
            org.apache.jackrabbit.oak.spi.blob.BlobStore blobStore = infrastructure.blobStore();
            this.blobStore = blobStore; // Store reference for genesis image upload
            this.fileStore = infrastructure.fileStore();
            this.nodeStore = infrastructure.nodeStore();
            this.readViewResources = infrastructure.readViewResources();
            this.httpServer = infrastructure.httpServer();
            this.revisionGc = infrastructure.revisionGc();
            String selfUrl = this.httpServer.getContext().selfUrl;
            
            genesisStartupCoordinator.initialize(
                new GenesisStartupCoordinator.StartupContext(
                    nodeStore,
                    fileStore,
                    blobStore,
                    selfUrl,
                    components()
                )
            );
            
        } catch (InvalidFileStoreVersionException e) {
            throw new IOException("Invalid FileStore version", e);
        }
        
        ServerActivationCoordinator.ActivationResult activation =
            serverActivationCoordinator.activate(
                new ServerActivationCoordinator.ActivationContext(
                    port,
                    fileStore,
                    nodeStore,
                    httpServer,
                    wallet,
                    storeDirectory,
                    this.blobStore,
                    aeronClusterService,
                    components(),
                    finalClusterWallet
                )
            );

        this.aeronClusterService = activation.aeronClusterService();
        this.aeronClusterLauncher = activation.launcher();
        startRevisionGc();
        
        // SEPOLIA_PHASE: Smart Contract Event Listener
        // This is where we'll listen to OakNetwork.sol contract events:
        //   - WriteProposed(address indexed wallet, bytes32 indexed writeId, uint256 payment)
        //   - WriteFinalized(bytes32 indexed writeId, bool approved)
        // 
        // Use the /v1/propose-write API for signed write transactions.
        log.info(
            "📝 Smart Contract Listener: NOT IMPLEMENTED\n"
                + "   Future: Listen to OakNetwork.sol events\n"
                + "   Current: Use /v1/propose-write API for signed write transactions\n"
                + "   Write Pattern: Wallet-based storage at /oak-chain/content/<address>/"
        );
        
        running = true;
        
        log.info(
            "===========================================\n"
                + "  Blockchain AEM - Global Store Server\n"
                + "===========================================\n"
                + "\n"
                + "Port:           {} (HTTP)\n"
                + "Store:          {}\n"
                + "Mount Path:     /oak-chain\n"
                + "Access:         READ-WRITE (for consensus)\n"
                + "Protocol:       HTTP segment transfer (Cold Standby pattern)\n"
                + "\n"
                + "Server started successfully!\n"
                + "Waiting for client connections...",
            port,
            storeDirectory
        );
    }

    /**
     * Starts member-local segment GC. The member index is this validator's Aeron node id, the
     * same {@code nodeId} the cluster was launched with; the count is the configured
     * Aeron membership. Without Aeron the validator is member 0 of 1.
     */
    void startRevisionGc() {
        if (revisionGc == null) {
            return;
        }
        AeronConsensusEngine engine = httpServer != null ? httpServer.getContext().aeronConsensusEngine : null;
        int memberCount = engine != null ? engine.getTotalMemberCount() : 1;
        int memberIndex = engine != null ? ValidatorConfiguration.current().get(AeronClusterConfig.class).nodeId() : 0;
        revisionGc.start(memberIndex, memberCount);
    }

    /**
     * Block until the server is stopped.
     */
    protected void awaitStop() {
        while (running) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }
    
    /**
     * Stop the server.
     */
    public void stop() {
        log.info("Shutting down global store server...");
        running = false;
        ServerContext serverContext = httpServer != null ? httpServer.getContext() : null;

        if (revisionGc != null) {
            quietly(revisionGc::close, "✅ Segment GC stopped", "Error stopping segment GC: {}");
        }
        if (aeronClusterService != null) {
            quietly(aeronClusterService::shutdown, "✅ Aeron Cluster stopped", "Error stopping Aeron Cluster: {}");
        } else if (aeronClusterLauncher != null) {
            quietly(aeronClusterLauncher::shutdown, "✅ Aeron Cluster stopped", "Error stopping Aeron Cluster: {}");
        }
        if (httpServer != null) {
            quietly(httpServer::stop, "✅ HTTP server stopped", "Error stopping HTTP server: {}");
        }

        shutdownManagedContext(serverContext);

        if (readViewResources != null) {
            quietly(readViewResources::close, "✅ Remote read-view resources closed",
                "Error closing remote read-view resources: {}");
        }
        if (fileStore != null) {
            quietly(fileStore::close, "✅ FileStore closed", "Error closing FileStore: {}");
        }
    }

    private void shutdownManagedContext(ServerContext serverContext) {
        if (serverContext == null) {
            return;
        }
        if (serverContext.proposalQueueManager != null) {
            quietly(serverContext.proposalQueueManager::stop, "✅ Proposal queue manager stopped",
                "Error stopping proposal queue manager: {}");
        }
        if (serverContext.proposalQueueManager != null && serverContext.proposalQueueManager.getBeaconClient() != null) {
            quietly(() -> serverContext.proposalQueueManager.getBeaconClient().stopBackgroundPolling(),
                "✅ Proposal queue BeaconChainClient stopped", "Error stopping proposal queue BeaconChainClient: {}");
        }
        if (serverContext.evmBridge != null) {
            quietly(serverContext.evmBridge::stop, "✅ EVM bridge stopped", "Error stopping EVM bridge: {}");
        }
        if (serverContext.aeronPrometheusMetrics != null) {
            quietly(serverContext.aeronPrometheusMetrics::close, "✅ Aeron Prometheus metrics stopped",
                "Error stopping Aeron Prometheus metrics: {}");
        }
    }

    /** Best-effort shutdown step: log success, or log the failure and carry on. */
    private void quietly(AutoCloseable step, String stoppedMessage, String errorFormat) {
        try {
            step.close();
            log.info(stoppedMessage);
        } catch (Exception e) {
            log.warn(errorFormat, e.getMessage());
        }
    }

    private AeronClusterConfig currentAeronConfig() {
        return aeronClusterService != null && aeronClusterService.getConfig() != null
            ? aeronClusterService.getConfig()
            : ValidatorConfiguration.current().get(AeronClusterConfig.class);
    }

    /**
     * Get the FileStore (for testing/debugging).
     */
    public FileStore getFileStore() {
        return fileStore;
    }
    /**
     * Main entry point.
     */
    public static void main(String[] args) {
        int port = 8090;
        String storeDir = "/var/oak-chain/segmentstore-composite-mount-oak-chain";
        String configDir = null;
        String secretsDir = null;
        boolean showHelp = false;
        
        // Parse arguments
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[i + 1]);
                i++;
            } else if ("--store".equals(args[i]) && i + 1 < args.length) {
                storeDir = args[i + 1];
                i++;
            } else if ("--config".equals(args[i]) && i + 1 < args.length) {
                configDir = args[i + 1];
                i++;
            } else if ("--secrets".equals(args[i]) && i + 1 < args.length) {
                secretsDir = args[i + 1];
                i++;
            } else if ("--help".equals(args[i]) || "-h".equals(args[i])) {
                showHelp = true;
            }
        }

        try {
            new ValidatorLoggingBootstrap().initialize(port, storeDir);
        } catch (IOException e) {
            LoggerFactory.getLogger(GlobalStoreServer.class).error("Failed to initialize validator logging", e);
        }

        if (showHelp) {
            LoggerFactory.getLogger(GlobalStoreServer.class).info(buildUsageText());
            return;
        }
        
        try {
            ValidatorConfiguration.rejectRemovedSystemProperties(System.getProperties());
            ValidatorConfiguration.install(ValidatorConfiguration.load(
                configDir != null ? Paths.get(configDir) : Paths.get(storeDir, "config"),
                configDir != null,
                System::getenv,
                secretsDir != null ? Paths.get(secretsDir) : null));
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(GlobalStoreServer.class).error("Invalid configuration: {}", e.getMessage());
            System.exit(1);
        }

        final GlobalStoreServer server = new GlobalStoreServer(port, storeDir);
        
        // Shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
        }));
        
        try {
            server.start();
        } catch (IOException | RuntimeException e) {
            // Exit even when a store thread opened before the failure would keep the JVM alive.
            LoggerFactory.getLogger(GlobalStoreServer.class).error("Failed to start server", e);
            System.exit(1);
        }
    }
    
    private static String buildUsageText() {
        String lineSeparator = System.lineSeparator();
        return "Blockchain AEM - Global Store Server" + lineSeparator
            + lineSeparator
            + "Usage: java -jar oak-segment-consensus.jar [options]" + lineSeparator
            + lineSeparator
            + "Options:" + lineSeparator
            + "  --port <port>        Server port (default: 8090)" + lineSeparator
            + "  --store <directory>  Segment store directory (default: /var/oak-chain/segmentstore-composite-mount-oak-chain)" + lineSeparator
            + "  --config <directory> OSGi configuration: one <PID>.cfg.json file per PID (default: <store>/config)" + lineSeparator
            + "  --secrets <directory> Files that $[secret:name] values read (default: none)" + lineSeparator
            + "  --help, -h           Show this help message" + lineSeparator
            + lineSeparator
            + "Example:" + lineSeparator
            + "  java -jar oak-segment-consensus.jar --port 8090 --store /var/oak-chain";
    }
}
