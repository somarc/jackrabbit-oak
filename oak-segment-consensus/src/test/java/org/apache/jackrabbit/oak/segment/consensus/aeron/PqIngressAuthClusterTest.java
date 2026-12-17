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

import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusteredService;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.logbuffer.Header;
import io.aeron.security.AuthenticationException;
import io.aeron.security.CredentialsSupplier;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.apache.jackrabbit.oak.segment.consensus.security.TrustedValidatorKeys;
import org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.HexFormat;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;

/**
 * A real one-member cluster built from the production contexts with ML-DSA-65 ingress authentication, and
 * real clients: only a trusted member that proves its key gets a session.
 */
public class PqIngressAuthClusterTest {

    @ClassRule
    public static final TemporaryFolder FOLDER = new TemporaryFolder(new File("target"));

    private static final Queue<String> PRINCIPALS = new ConcurrentLinkedQueue<>();
    private static final Queue<Throwable> ERRORS = new ConcurrentLinkedQueue<>();

    private static String previousPortBase;
    private static int portBase;
    private static String aeronDir;
    private static ValidatorPqIdentity member;
    private static ValidatorPqIdentity stranger;
    private static ClusteredMediaDriver driver;
    private static ClusteredServiceContainer container;

    @BeforeClass
    public static void launchCluster() throws Exception {
        File root = FOLDER.newFolder("cluster");
        member = ValidatorPqIdentity.createOrLoad(new File(root, "member.properties").toPath(), null);
        stranger = ValidatorPqIdentity.createOrLoad(new File(root, "stranger.properties").toPath(), null);
        IngressAuth auth = IngressAuth.of(member,
            TrustedValidatorKeys.parse(List.of("validator-0 " + member.publicKeyBase64())));

        previousPortBase = System.getProperty(AeronClusterTopology.PORT_BASE_PROPERTY);
        portBase = 39_000 + ThreadLocalRandom.current().nextInt(200) * 10;
        System.setProperty(AeronClusterTopology.PORT_BASE_PROPERTY, String.valueOf(portBase));
        aeronDir = new File(root, "aeron").getAbsolutePath();

        AeronClusterContextFactory.LaunchContexts contexts = AeronClusterContextFactory.create(
            0, root, new RecordingService(), aeronDir, "127.0.0.1", List.of("127.0.0.1"),
            mock(ShutdownSignalBarrier.class), component -> { }, 131072, 131072, 65536, 10_000, 65536,
            new AeronClusterLauncher.SessionTimeoutConfig(TimeUnit.SECONDS.toNanos(10), "test"),
            ERRORS::add, ERRORS::add, ERRORS::add, auth.authenticatorSupplier());
        driver = ClusteredMediaDriver.launch(contexts.mediaDriverContext, contexts.archiveContext,
            contexts.consensusModuleContext);
        container = ClusteredServiceContainer.launch(contexts.clusteredServiceContext);
    }

    @AfterClass
    public static void closeCluster() {
        if (container != null) {
            container.close();
        }
        if (driver != null) {
            driver.close();
        }
        if (previousPortBase == null) {
            System.clearProperty(AeronClusterTopology.PORT_BASE_PROPERTY);
        } else {
            System.setProperty(AeronClusterTopology.PORT_BASE_PROPERTY, previousPortBase);
        }
    }

    @Test
    public void trustedMemberGetsASessionWithItsFingerprintAsPrincipal() {
        try (AeronCluster client = connect(new PqIngressCredentials(member))) {
            assertFalse(client.isClosed());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!PRINCIPALS.contains(member.fingerprintHex()) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(PRINCIPALS.contains(member.fingerprintHex()));
        }
    }

    @Test
    public void untrustedKeyIsRejected() {
        assertRejected(new PqIngressCredentials(stranger));
    }

    @Test
    public void missingCredentialsAreRejected() {
        assertRejected(null);
    }

    @Test
    public void trustedFingerprintWithAnotherKeysSignatureIsRejected() {
        PqIngressCredentials victim = new PqIngressCredentials(member);
        PqIngressCredentials impostor = new PqIngressCredentials(stranger);
        assertRejected(new CredentialsSupplier() {
            @Override
            public byte[] encodedCredentials() {
                return victim.encodedCredentials();
            }

            @Override
            public byte[] onChallenge(byte[] challenge) {
                byte[] response = impostor.onChallenge(challenge);
                System.arraycopy(victim.encodedCredentials(), 0, response, 0,
                    PqIngressAuthenticator.CREDENTIALS_LENGTH);
                return response;
            }
        });
    }

    private static void assertRejected(CredentialsSupplier credentials) {
        try (AeronCluster client = connect(credentials)) {
            fail("Session must be rejected, got " + client.clusterSessionId());
        } catch (AuthenticationException expected) {
            // rejected by the authenticator
        }
    }

    private static AeronCluster connect(CredentialsSupplier credentials) {
        String ingress = "0=127.0.0.1:"
            + AeronClusterTopology.calculatePort(portBase, 0, AeronClusterTopology.CLIENT_FACING_PORT_OFFSET);
        return AeronCluster.connect(AeronInternalClusterClientConnector.clientContext(aeronDir,
                new AeronIngressEndpointPlanner.Plan(ingress, "127.0.0.1"), new BackoffIdleStrategy(), credentials)
            .messageTimeoutNs(TimeUnit.SECONDS.toNanos(20)));
    }

    private static final class RecordingService implements ClusteredService {
        @Override
        public void onStart(Cluster cluster, Image snapshotImage) {
        }

        @Override
        public void onSessionOpen(ClientSession session, long timestamp) {
            PRINCIPALS.add(HexFormat.of().formatHex(session.encodedPrincipal()));
        }

        @Override
        public void onSessionClose(ClientSession session, long timestamp, CloseReason closeReason) {
        }

        @Override
        public void onSessionMessage(ClientSession session, long timestamp, DirectBuffer buffer, int offset,
                                     int length, Header header) {
        }

        @Override
        public void onTimerEvent(long correlationId, long timestamp) {
        }

        @Override
        public void onTakeSnapshot(ExclusivePublication snapshotPublication) {
        }

        @Override
        public void onRoleChange(Cluster.Role newRole) {
        }

        @Override
        public void onTerminate(Cluster cluster) {
        }
    }

    @Test
    public void clusterReportedNoErrors() {
        assertEquals(List.of(), List.copyOf(ERRORS));
    }
}
