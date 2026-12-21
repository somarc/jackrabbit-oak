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

import io.aeron.AeronCounters;
import io.aeron.cluster.ClusterControl;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.ElectionState;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.codecs.mark.ClusterComponentType;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusterMarkFile;
import io.aeron.driver.reports.LossReport;
import io.aeron.driver.status.StreamCounter;
import io.aeron.driver.status.SystemCounterDescriptor;
import org.agrona.concurrent.SystemEpochClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.errors.DistinctErrorLog;
import org.agrona.concurrent.status.CountersManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AeronStatViewTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder(new File("target"));

    private final CountersManager counters = new CountersManager(
        new UnsafeBuffer(ByteBuffer.allocateDirect(256 * 1024)), new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)));

    @Test
    public void clusterCountersDecodeToAeronEnumNames() {
        counter("Cluster node role", AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID, Cluster.Role.LEADER.code());
        counter("Consensus Module state", AeronCounters.CLUSTER_CONSENSUS_MODULE_STATE_TYPE_ID,
            ConsensusModule.State.ACTIVE.code());
        counter("Cluster election state", AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID, ElectionState.CLOSED.code());
        counter("Cluster control toggle", AeronCounters.CLUSTER_CONTROL_TOGGLE_TYPE_ID,
            ClusterControl.ToggleState.NEUTRAL.code());
        counter("Cluster commit-pos:", AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID, 4896);
        counter("Cluster leadership term id", AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID, 3);
        counter("Cluster election count", AeronCounters.CLUSTER_ELECTION_COUNT_TYPE_ID, 1);

        Map<String, Object> cluster = AeronStatView.cluster(AeronStatView.read(counters));

        assertEquals("LEADER", cluster.get("role"));
        assertEquals("ACTIVE", cluster.get("consensusModuleState"));
        assertEquals("CLOSED", cluster.get("electionState"));
        assertEquals("NEUTRAL", cluster.get("controlToggle"));
        assertEquals(4896L, cluster.get("commitPosition"));
        assertEquals(3L, cluster.get("leadershipTermId"));
        assertEquals(1L, cluster.get("electionCount"));
        assertNull(cluster.get("snapshotCount"));
    }

    @Test
    public void unknownEnumCodesAreShownRatherThanDropped() {
        counter("Cluster election state", AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID, 99);
        counter("Cluster control toggle", AeronCounters.CLUSTER_CONTROL_TOGGLE_TYPE_ID, 42);

        Map<String, Object> cluster = AeronStatView.cluster(AeronStatView.read(counters));

        assertEquals("UNKNOWN(99)", cluster.get("electionState"));
        assertEquals("UNKNOWN(42)", cluster.get("controlToggle"));
    }

    @Test
    public void systemCountersAreNamedByTheirDescriptorAndErrorsAreCritical() {
        systemCounter(SystemCounterDescriptor.ERRORS, 2);
        systemCounter(SystemCounterDescriptor.BYTES_SENT, 59_800_352);

        List<AeronStatView.Counter> read = AeronStatView.read(counters);
        List<Map<String, Object>> driver = AeronStatView.driver(read);
        List<Map<String, Object>> watch = AeronStatView.watch(AeronStatView.cluster(read), AeronStatView.archive(read), driver);

        assertEquals("ERRORS", driver.get(0).get("name"));
        assertEquals(SystemCounterDescriptor.ERRORS.id(), driver.get(0).get("id"));
        assertEquals(2L, driver.get(0).get("value"));
        assertEquals("BYTES_SENT", driver.get(1).get("name"));
        assertEquals(1, watch.size());
        assertEquals("driverErrors", watch.get(0).get("key"));
        assertEquals(AeronStatView.CRITICAL, watch.get(0).get("severity"));
    }

    @Test
    public void archiveRecordingsAndStreamsAreListedByType() {
        counter("rec-pos: 0 -357470811 100 aeron:udp?alias=log", AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID, 779_200);
        counter("Archive Control Sessions", AeronCounters.ARCHIVE_CONTROL_SESSIONS_TYPE_ID, 1);
        counters.newCounter("pub-pos (sampled): 5 77 108 aeron:udp?endpoint=127.0.0.1:9103",
            AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, key -> {
                key.putLong(StreamCounter.REGISTRATION_ID_OFFSET, 5);
                key.putInt(StreamCounter.SESSION_ID_OFFSET, 77);
                key.putInt(StreamCounter.STREAM_ID_OFFSET, 108);
                key.putStringAscii(StreamCounter.CHANNEL_OFFSET, "aeron:udp?endpoint=127.0.0.1:9103");
            }).set(96);
        counter("Cluster commit-pos:", AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID, 779_200);

        List<AeronStatView.Counter> read = AeronStatView.read(counters);
        Map<String, Object> archive = AeronStatView.archive(read);
        List<Map<String, Object>> streams = AeronStatView.streams(read);

        assertEquals(1L, archive.get("controlSessions"));
        List<?> recordings = (List<?>) archive.get("recordings");
        assertEquals(1, recordings.size());
        assertEquals(779_200L, ((Map<?, ?>) recordings.get(0)).get("position"));
        assertEquals(1, streams.size());
        assertEquals("DRIVER_PUBLISHER_POS", streams.get(0).get("type"));
        assertEquals(77, streams.get(0).get("sessionId"));
        assertEquals(108, streams.get(0).get("streamId"));
        assertEquals("aeron:udp?endpoint=127.0.0.1:9103", streams.get(0).get("channel"));
        assertNull(AeronStatView.read(counters).get(1).sessionId());
        assertEquals(Integer.valueOf(0), AeronStatView.read(counters).get(0).sessionId());
        assertEquals("CLUSTER_COMMIT_POSITION", AeronStatView.typeName(AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID));
        assertEquals("TYPE_9999", AeronStatView.typeName(9999));
    }

    @Test
    public void appendPositionIsTheLogRecordingOfTheLogStreamsSession() {
        streamCounter("rcv-pos: 9 -628763551 100 aeron:udp?alias=log", AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, -628763551, 100, 6144);
        streamCounter("rcv-pos: 9 77 108 aeron:udp?endpoint=127.0.0.1:9003", AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 77, 108, 96);
        recording("rec-pos: 1 77 108 other", 77, 96);
        recording("rec-pos: 0 -628763551 100 aeron:udp?alias=log", -628763551, 6144);

        assertEquals(6144L, AeronStatView.cluster(AeronStatView.read(counters)).get("appendPosition"));
    }

    @Test
    public void appendPositionIsAbsentWithoutALogRecording() {
        streamCounter("rcv-pos: 9 77 108 aeron:udp?endpoint=127.0.0.1:9003", AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 77, 108, 96);

        assertNull(AeronStatView.cluster(AeronStatView.read(counters)).get("appendPosition"));
    }

    @Test
    public void watchOrdersBySeverityAndReadsStallsAgainstTheirWorstCycle() {
        Map<String, Object> cluster = new LinkedHashMap<>();
        cluster.put("errors", 1L);
        cluster.put("electionState", ElectionState.CANVASS.name());
        cluster.put("consensusModuleState", ConsensusModule.State.ACTIVE.name());
        List<Map<String, Object>> driver = new ArrayList<>();
        driver.add(system(SystemCounterDescriptor.NAK_MESSAGES_SENT, 1));
        driver.add(system(SystemCounterDescriptor.SENDER_CYCLE_TIME_THRESHOLD_EXCEEDED, 2));
        driver.add(system(SystemCounterDescriptor.SENDER_MAX_CYCLE_TIME, 5_000_000));
        driver.add(system(SystemCounterDescriptor.CONDUCTOR_CYCLE_TIME_THRESHOLD_EXCEEDED, 1393));
        driver.add(system(SystemCounterDescriptor.CONDUCTOR_MAX_CYCLE_TIME, 1_232_996_334));

        List<Map<String, Object>> watch = AeronStatView.watch(cluster, new LinkedHashMap<>(), driver);

        assertEquals(List.of("clusterErrors", "election", "conductorStalls", "naksSent", "senderStalls"), keys(watch));
        assertEquals(AeronStatView.DEGRADED, watch.get(2).get("severity"));
        assertTrue(((String) watch.get(2).get("reading")).contains("1.23 s"));
        assertEquals(AeronStatView.NOTICE, watch.get(4).get("severity"));
        assertTrue(((String) watch.get(4).get("reading")).contains("5.0 ms"));
    }

    @Test
    public void snapshotInProgressIsANoticeAndAQuietClusterIsAllClear() {
        Map<String, Object> cluster = new LinkedHashMap<>();
        cluster.put("electionState", ElectionState.CLOSED.name());
        cluster.put("consensusModuleState", ConsensusModule.State.ACTIVE.name());
        cluster.put("errors", 0L);
        assertTrue(AeronStatView.watch(cluster, new LinkedHashMap<>(), List.of()).isEmpty());

        cluster.put("consensusModuleState", ConsensusModule.State.SNAPSHOT.name());
        List<Map<String, Object>> watch = AeronStatView.watch(cluster, new LinkedHashMap<>(), List.of());
        assertEquals(1, watch.size());
        assertEquals(AeronStatView.NOTICE, watch.get(0).get("severity"));
    }

    @Test
    public void recordingLogIsDecodedAsAeronWroteIt() throws Exception {
        File clusterDir = folder.newFolder("cluster");
        try (RecordingLog log = new RecordingLog(clusterDir, true)) {
            log.appendTerm(0, 0, 0, 100);
            log.commitLogPosition(0, 1344);
            log.appendTerm(0, 1, 1344, 200);
            log.appendSnapshot(5, 1, 1344, 2000, 300, 0);
            log.appendSnapshot(6, 1, 1344, 2000, 300, ConsensusModule.Configuration.SERVICE_ID);
            log.appendStandbySnapshot(7, 1, 1344, 2000, 400, 0, "standby-host:8010");
            log.appendTerm(0, 2, 2592, 500);
        }

        Map<String, Object> decoded = AeronStatView.recordingLog(
            Files.readAllBytes(new File(clusterDir, RecordingLog.RECORDING_LOG_FILE_NAME).toPath()));

        List<?> terms = (List<?>) decoded.get("terms");
        List<?> snapshots = (List<?>) decoded.get("snapshots");
        assertEquals(3, terms.size());
        Map<?, ?> first = (Map<?, ?>) terms.get(0);
        assertEquals(0L, first.get("leadershipTermId"));
        assertEquals(1344L, first.get("logPosition"));
        assertEquals(false, first.get("open"));
        Map<?, ?> last = (Map<?, ?>) terms.get(2);
        assertEquals(2L, last.get("leadershipTermId"));
        assertEquals(2592L, last.get("termBaseLogPosition"));
        assertNull(last.get("logPosition"));
        assertEquals(true, last.get("open"));
        assertEquals(3, snapshots.size());
        assertEquals(0, ((Map<?, ?>) snapshots.get(0)).get("serviceId"));
        assertEquals(-1, ((Map<?, ?>) snapshots.get(1)).get("serviceId"));
        Map<?, ?> standby = (Map<?, ?>) snapshots.get(2);
        assertEquals(true, standby.get("standby"));
        assertEquals("standby-host:8010", standby.get("archiveEndpoint"));
        assertEquals(true, standby.get("valid"));
    }

    @Test
    public void distinctErrorsAreCountedOnceWithTheirFirstLine() {
        UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024));
        DistinctErrorLog log = new DistinctErrorLog(buffer, SystemEpochClock.INSTANCE);
        IllegalStateException error = new IllegalStateException("leader heartbeat timeout");
        log.record(error);
        log.record(error);

        List<Map<String, Object>> entries = AeronStatView.distinctErrors(buffer, "driver");

        assertEquals(1, entries.size());
        assertEquals("driver", entries.get(0).get("component"));
        assertEquals(2, entries.get(0).get("observationCount"));
        assertEquals("java.lang.IllegalStateException: leader heartbeat timeout", entries.get(0).get("message"));
        assertTrue(((String) entries.get(0).get("detail")).contains("AeronStatViewTest"));
    }

    @Test
    public void lossReportListsEachLossyStream() {
        UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024));
        new LossReport(buffer).createEntry(7200, 1_000, -185_161_071, 100, "aeron:udp?alias=log", "127.0.0.1:58967");

        List<?> entries = (List<?>) AeronStatView.lossReport(buffer).get("entries");

        assertEquals(1, entries.size());
        Map<?, ?> entry = (Map<?, ?>) entries.get(0);
        assertEquals(7200L, entry.get("totalBytesLost"));
        assertEquals(100, entry.get("streamId"));
        assertEquals("aeron:udp?alias=log", entry.get("channel"));
        assertEquals("127.0.0.1:58967", entry.get("source"));
    }

    @Test
    public void errorsReadEveryClusterMarkFileAndNameUnreadableLogs() throws Exception {
        File aeronDir = folder.newFolder("aeron");
        File clusterDir = folder.newFolder("cluster-marks");
        try (ClusterMarkFile module = new ClusterMarkFile(new File(clusterDir, ClusterMarkFile.FILENAME),
            ClusterComponentType.CONSENSUS_MODULE, ClusterMarkFile.ERROR_BUFFER_MIN_LENGTH, SystemEpochClock.INSTANCE, 0, 4096);
             ClusterMarkFile service = new ClusterMarkFile(new File(clusterDir, ClusterMarkFile.markFilenameForService(0)),
                 ClusterComponentType.CONTAINER, ClusterMarkFile.ERROR_BUFFER_MIN_LENGTH, SystemEpochClock.INSTANCE, 0, 4096)) {
            new DistinctErrorLog(module.errorBuffer(), SystemEpochClock.INSTANCE)
                .record(new IllegalStateException("WARN - leader heartbeat timeout"));
            assertTrue(service.errorBuffer().capacity() > 0);

            Map<String, Object> errors = AeronStatView.errors(aeronDir, clusterDir);

            Map<?, ?> components = (Map<?, ?>) errors.get("components");
            assertTrue(((Map<?, ?>) components.get("driver")).get("unavailable").toString().contains("cnc.dat"));
            assertEquals(1, components.get("consensus module"));
            assertEquals(0, components.get("service 0"));
            assertEquals(1, errors.get("distinctCount"));
            Map<?, ?> entry = (Map<?, ?>) ((List<?>) errors.get("entries")).get(0);
            assertEquals("consensus module", entry.get("component"));
            assertEquals("java.lang.IllegalStateException: WARN - leader heartbeat timeout", entry.get("message"));
        }
    }

    @Test
    public void snapshotKeepsCountersWhenFilesAreMissing() throws Exception {
        counter("Cluster commit-pos:", AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID, 4896);
        File aeronDir = folder.newFolder("empty-aeron");
        File clusterDir = folder.newFolder("empty-cluster");

        Map<String, Object> view = AeronStatView.snapshot(counters, aeronDir, clusterDir, 1234L);

        assertEquals(AeronStatView.CONTRACT_VERSION, view.get("contractVersion"));
        assertEquals(1234L, view.get("readAtMs"));
        assertEquals(1, ((List<?>) view.get("counters")).size());
        assertEquals(4896L, ((Map<?, ?>) view.get("cluster")).get("commitPosition"));
        assertTrue(((Map<?, ?>) view.get("recordingLog")).containsKey("unavailable"));
        assertTrue(((Map<?, ?>) view.get("loss")).containsKey("unavailable"));
        assertEquals(0, ((Map<?, ?>) view.get("errors")).get("distinctCount"));
        assertFalse(((Map<?, ?>) view.get("sources")).isEmpty());
    }

    private void counter(String label, int typeId, long value) {
        counters.newCounter(label, typeId).set(value);
    }

    private void streamCounter(String label, int typeId, int sessionId, int streamId, long value) {
        counters.newCounter(label, typeId, key -> {
            key.putInt(StreamCounter.SESSION_ID_OFFSET, sessionId);
            key.putInt(StreamCounter.STREAM_ID_OFFSET, streamId);
            key.putStringAscii(StreamCounter.CHANNEL_OFFSET, label);
        }).set(value);
    }

    private void recording(String label, int sessionId, long value) {
        counters.newCounter(label, AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID, key -> key.putInt(8, sessionId)).set(value);
    }

    private void systemCounter(SystemCounterDescriptor descriptor, long value) {
        counters.newCounter(descriptor.label(), AeronCounters.DRIVER_SYSTEM_COUNTER_TYPE_ID,
            key -> key.putInt(0, descriptor.id())).set(value);
    }

    private static Map<String, Object> system(SystemCounterDescriptor descriptor, long value) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", descriptor.id());
        entry.put("name", descriptor.name());
        entry.put("value", value);
        return entry;
    }

    private static List<Object> keys(List<Map<String, Object>> watch) {
        return watch.stream().map(entry -> entry.get("key")).toList();
    }
}
