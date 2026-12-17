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
package org.apache.jackrabbit.oak.segment.consensus.aeron;

import io.aeron.cluster.ConsensusModule;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

/**
 * This member's place in its Aeron cluster and the Aeron transport settings. Aeron and Agrona's own
 * system properties ({@code aeron.dir}, {@code aeron.rcv.initial.window.length}) stay JVM options.
 */
@ObjectClassDefinition(
    name = "Oak Chain - Aeron Cluster",
    description = "Consensus membership, member identity and Aeron Cluster transport. Every member of a cluster "
        + "needs the same hostnames, base port and peer URL set; changes apply on restart."
)
public @interface AeronClusterConfig {

    @AttributeDefinition(name = "Enabled",
        description = "Start Aeron Cluster consensus. When false, Aeron does not start and writes return 503.")
    boolean enabled() default false;

    @AttributeDefinition(name = "Node ID", description = "This member's index in Hostnames.")
    int nodeId() default 0;

    @AttributeDefinition(name = "Hostnames",
        description = "Host of each member, in member order; the count sets the cluster size on a fresh start. "
            + "Empty: this member alone.")
    String[] hostnames() default {};

    @AttributeDefinition(name = "Base Port",
        description = "Aeron uses UDP ports basePort + 100 x nodeId + 1 to 7.")
    int basePort() default AeronClusterTopology.DEFAULT_PORT_BASE;

    @AttributeDefinition(name = "Self URL",
        description = "This member's HTTP URL, as its peers reach it. Empty: http://localhost:<port>.")
    String selfUrl() default "";

    @AttributeDefinition(name = "Peer URLs", description = "HTTP URLs of the other members.")
    String[] peerUrls() default {};

    @AttributeDefinition(name = "Observe Elections", description = "Observe elections before the genesis write.")
    boolean observeElections() default false;

    @AttributeDefinition(name = "Log Cluster State Details", description = "Verbose cluster startup logging.")
    boolean logClusterStateDetails() default false;

    @AttributeDefinition(name = "Cluster Environment", description = "Environment label (dev, staging, prod); reported only.")
    String clusterEnvironment() default "";

    @AttributeDefinition(name = "Session Timeout (s)", description = "Aeron cluster client session timeout.")
    int sessionTimeoutSeconds() default AeronClusterLauncher.DEFAULT_SESSION_TIMEOUT_SECONDS;

    @AttributeDefinition(name = "Media Driver Timeout (ms)",
        description = "Media driver liveness timeout (driverTimeoutMs). It also bounds how long a restart waits for a "
            + "killed driver's directory.")
    int mediaDriverTimeoutMs() default AeronClusterLauncher.DEFAULT_DRIVER_TIMEOUT_MS;

    @AttributeDefinition(name = "Socket Send Buffer (bytes)", description = "Media driver SO_SNDBUF.")
    int socketSendBufferBytes() default AeronClusterLauncher.DEFAULT_SOCKET_SNDBUF_BYTES;

    @AttributeDefinition(name = "Socket Receive Buffer (bytes)",
        description = "Media driver SO_RCVBUF; at least the initial window length (aeron.rcv.initial.window.length), "
            + "or Aeron refuses to start. 0: the initial window length.")
    int socketReceiveBufferBytes() default 0;

    @AttributeDefinition(name = "Publication Term Buffer Length (bytes)", description = "Media driver publication term buffer length.")
    int publicationTermBufferLengthBytes() default AeronClusterLauncher.DEFAULT_PUBLICATION_TERM_BUFFER_LENGTH_BYTES;

    @AttributeDefinition(name = "Cluster Term Length (bytes)", description = "Term length of the ingress and log channels.")
    int clusterTermLengthBytes() default AeronClusterLauncher.DEFAULT_CLUSTER_TERM_LENGTH_BYTES;

    @AttributeDefinition(name = "Max Concurrent Sessions", description = "Consensus module client session limit.")
    int maxConcurrentSessions() default ConsensusModule.Configuration.MAX_CONCURRENT_SESSIONS_DEFAULT;

    @AttributeDefinition(name = "Snapshot Interval (ms)",
        description = "The leader requests an Aeron snapshot this often; 0 disables the time trigger.")
    long snapshotIntervalMs() default SnapshotTrigger.DEFAULT_INTERVAL_MS;

    @AttributeDefinition(name = "Snapshot Entry Interval",
        description = "The leader requests an Aeron snapshot after this many applied entries; 0 disables the entry trigger.")
    long snapshotEntryInterval() default SnapshotTrigger.DEFAULT_ENTRY_INTERVAL;

    @AttributeDefinition(name = "Reachability Cache (ms)", description = "How long a peer reachability probe result is reused.")
    long reachabilityCacheMs() default 5000L;

    @AttributeDefinition(name = "Reachability Connect Timeout (ms)", description = "Peer reachability probe connect timeout.")
    int reachabilityConnectTimeoutMs() default 1500;

    @AttributeDefinition(name = "Reachability Read Timeout (ms)", description = "Peer reachability probe read timeout.")
    int reachabilityReadTimeoutMs() default 1500;

    @AttributeDefinition(name = "Ingress Authentication",
        description = "off, or ml-dsa-65: the consensus module admits only sessions of members listed in the trusted keys "
            + "that prove their ML-DSA-65 identity. Every member needs the same mode and keys.")
    String ingressAuth() default IngressAuth.MODE_OFF;

    @AttributeDefinition(name = "Ingress Identity",
        description = "This member's ML-DSA-65 identity file. Empty: pq-identity.properties in the store directory.")
    String ingressAuthIdentity() default "";

    @AttributeDefinition(name = "Ingress Trusted Keys",
        description = "Trusted member keys. Empty: pq-trusted-keys.txt in the directory above the store.")
    String ingressAuthTrustedKeys() default "";

    @AttributeDefinition(name = "Peer Probe Mode",
        description = "http: health probes each peer over HTTP; none: no peer probes.")
    String peerProbeMode() default "http";
}
