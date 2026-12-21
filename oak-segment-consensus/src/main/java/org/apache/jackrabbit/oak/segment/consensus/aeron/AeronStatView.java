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
import io.aeron.AeronVersion;
import io.aeron.CncFileDescriptor;
import io.aeron.CommonContext;
import io.aeron.cluster.ClusterControl;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.ElectionState;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.codecs.mark.MarkFileHeaderDecoder;
import io.aeron.cluster.codecs.mark.MessageHeaderDecoder;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusterMarkFile;
import io.aeron.driver.reports.LossReportReader;
import io.aeron.driver.reports.LossReportUtil;
import io.aeron.driver.status.StreamCounter;
import io.aeron.driver.status.SystemCounterDescriptor;
import org.agrona.BitUtil;
import org.agrona.IoUtil;
import org.agrona.concurrent.AtomicBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.errors.ErrorLogReader;
import org.agrona.concurrent.status.CountersReader;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;

/**
 * Read-only view of this validator's Aeron state, as Aeron's own AeronStat, ErrorStat, LossStat
 * and ClusterTool print it: every counter of the media driver's CnC file, the cluster and archive
 * counters by name, the distinct error log, the loss report and the recording log's terms and
 * snapshots. Nothing here writes to an Aeron file; {@code recording.log} is read as a copy because
 * {@link RecordingLog} opens it for writing.
 */
public final class AeronStatView {

    public static final String CONTRACT_VERSION = "aeron.stat.v1";

    static final String NOTICE = "notice";
    static final String DEGRADED = "degraded";
    static final String CRITICAL = "critical";

    private static final int RECORDING_LOG_ALIGNMENT = 64;
    /** Session id offset in an archive recording-position key ({@code RecordingPos}, whose constant is package-private). */
    private static final int RECORDING_SESSION_ID_OFFSET = 8;
    private static final int LOG_STREAM_ID = 100;
    private static final int STANDBY_ENTRY_HEADER_LENGTH = RecordingLog.ENDPOINT_OFFSET + BitUtil.SIZE_OF_INT;
    private static final int MAX_ERROR_DETAIL_CHARS = 4000;
    private static final long CYCLE_STALL_DEGRADED_NS = 100_000_000L;
    private static final Map<Integer, String> TYPE_NAMES = typeNames();

    /** Stream counters whose key is laid out by {@link StreamCounter}: registration, session, stream, channel. */
    private static final Set<Integer> STREAM_KEYED_TYPES = Set.of(
        AeronCounters.DRIVER_PUBLISHER_LIMIT_TYPE_ID, AeronCounters.DRIVER_SENDER_POSITION_TYPE_ID,
        AeronCounters.DRIVER_RECEIVER_HWM_TYPE_ID, AeronCounters.DRIVER_SUBSCRIBER_POSITION_TYPE_ID,
        AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, AeronCounters.DRIVER_SENDER_LIMIT_TYPE_ID,
        AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, AeronCounters.DRIVER_SENDER_BPE_TYPE_ID);

    /**
     * One allocated counter; {@code key} is the first int of its key, the descriptor id of a system counter.
     * Stream counters also carry their session, stream and channel, which match a sender's publication to
     * the image a receiver keeps for it.
     */
    public record Counter(int id, int typeId, int key, String label, long value,
                          Integer sessionId, Integer streamId, String channel) {
    }

    private AeronStatView() {
    }

    /**
     * The whole view. Each section reads on its own; one that cannot be read carries
     * {@code unavailable} with the reason instead of failing the rest.
     */
    public static Map<String, Object> snapshot(CountersReader reader, File aeronDir, File clusterDir, long nowMs) {
        List<Counter> counters = read(reader);
        Map<String, Object> cluster = cluster(counters);
        Map<String, Object> archive = archive(counters);
        List<Map<String, Object>> driver = driver(counters);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("contractVersion", CONTRACT_VERSION);
        view.put("readAtMs", nowMs);
        view.put("aeronVersion", AeronVersion.VERSION);
        view.put("aeronDirectory", aeronDir.getAbsolutePath());
        view.put("cluster", cluster);
        view.put("archive", archive);
        view.put("watch", watch(cluster, archive, driver));
        view.put("driver", driver);
        view.put("streams", streams(counters));
        view.put("counters", counters.stream().map(AeronStatView::toMap).toList());
        view.put("recordingLog", section(() -> recordingLog(Files.readAllBytes(
            new File(clusterDir, RecordingLog.RECORDING_LOG_FILE_NAME).toPath()))));
        view.put("errors", errors(aeronDir, clusterDir));
        view.put("loss", section(() -> withMapped(LossReportUtil.file(aeronDir.getAbsolutePath()),
            buffer -> lossReport(new UnsafeBuffer(buffer)))));
        view.put("sources", Map.of(
            "counters", "cnc.dat counters (CountersReader)",
            "errors", "distinct error logs of cnc.dat and the cluster mark files (ErrorLogReader)",
            "loss", LossReportUtil.LOSS_REPORT_FILE_NAME + " (LossReportReader)",
            "recordingLog", "cluster/" + RecordingLog.RECORDING_LOG_FILE_NAME));
        return view;
    }

    public static List<Counter> read(CountersReader reader) {
        List<Counter> counters = new ArrayList<>();
        reader.forEach((CountersReader.MetaData) (id, typeId, keyBuffer, label) -> {
            boolean stream = STREAM_KEYED_TYPES.contains(typeId);
            boolean recording = typeId == AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID;
            counters.add(new Counter(id, typeId, keyBuffer.capacity() >= BitUtil.SIZE_OF_INT ? keyBuffer.getInt(0) : 0,
                label, reader.getCounterValue(id),
                stream ? Integer.valueOf(keyBuffer.getInt(StreamCounter.SESSION_ID_OFFSET))
                    : recording ? Integer.valueOf(keyBuffer.getInt(RECORDING_SESSION_ID_OFFSET)) : null,
                stream ? keyBuffer.getInt(StreamCounter.STREAM_ID_OFFSET) : null,
                stream ? keyBuffer.getStringAscii(StreamCounter.CHANNEL_OFFSET) : null));
        });
        return counters;
    }

    /** The consensus module's own counters, decoded to Aeron's enum names. */
    public static Map<String, Object> cluster(List<Counter> counters) {
        Map<String, Object> cluster = new LinkedHashMap<>();
        cluster.put("role", decode(counters, AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID, Cluster.Role::get));
        cluster.put("consensusModuleState", decode(counters, AeronCounters.CLUSTER_CONSENSUS_MODULE_STATE_TYPE_ID,
            ConsensusModule.State::get));
        cluster.put("electionState", decode(counters, AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID, ElectionState::get));
        cluster.put("controlToggle", decode(counters, AeronCounters.CLUSTER_CONTROL_TOGGLE_TYPE_ID,
            AeronStatView::toggleState));
        cluster.put("leadershipTermId", value(counters, AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID));
        cluster.put("commitPosition", value(counters, AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID));
        cluster.put("appendPosition", appendPosition(counters));
        cluster.put("electionCount", value(counters, AeronCounters.CLUSTER_ELECTION_COUNT_TYPE_ID));
        cluster.put("snapshotCount", value(counters, AeronCounters.CLUSTER_SNAPSHOT_COUNTER_TYPE_ID));
        cluster.put("errors", value(counters, AeronCounters.CLUSTER_CONSENSUS_MODULE_ERROR_COUNT_TYPE_ID));
        cluster.put("serviceErrors", value(counters, AeronCounters.CLUSTER_CLUSTERED_SERVICE_ERROR_COUNT_TYPE_ID));
        cluster.put("clientTimeouts", value(counters, AeronCounters.CLUSTER_CLIENT_TIMEOUT_COUNT_TYPE_ID));
        cluster.put("invalidRequests", value(counters, AeronCounters.CLUSTER_INVALID_REQUEST_COUNT_TYPE_ID));
        cluster.put("maxCycleTimeNs", value(counters, AeronCounters.CLUSTER_MAX_CYCLE_TIME_TYPE_ID));
        cluster.put("cycleTimeThresholdExceeded",
            value(counters, AeronCounters.CLUSTER_CYCLE_TIME_THRESHOLD_EXCEEDED_TYPE_ID));
        cluster.put("serviceMaxCycleTimeNs", value(counters, AeronCounters.CLUSTER_CLUSTERED_SERVICE_MAX_CYCLE_TIME_TYPE_ID));
        cluster.put("serviceCycleTimeThresholdExceeded",
            value(counters, AeronCounters.CLUSTER_CLUSTERED_SERVICE_CYCLE_TIME_THRESHOLD_EXCEEDED_TYPE_ID));
        return cluster;
    }

    /**
     * How far this member has recorded the cluster log: the archive's recording position for the log
     * stream's session. Raft's commit position is a majority of these.
     */
    static Long appendPosition(List<Counter> counters) {
        Set<Integer> logSessions = new HashSet<>();
        for (Counter counter : counters) {
            if (counter.streamId() != null && counter.streamId() == LOG_STREAM_ID) {
                logSessions.add(counter.sessionId());
            }
        }
        for (Counter counter : counters) {
            if (counter.typeId() == AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID && logSessions.contains(counter.sessionId())) {
                return counter.value();
            }
        }
        return null;
    }

    public static Map<String, Object> archive(List<Counter> counters) {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("errors", value(counters, AeronCounters.ARCHIVE_ERROR_COUNT_TYPE_ID));
        archive.put("controlSessions", value(counters, AeronCounters.ARCHIVE_CONTROL_SESSIONS_TYPE_ID));
        archive.put("recordingSessions", value(counters, AeronCounters.ARCHIVE_RECORDING_SESSION_COUNT_TYPE_ID));
        archive.put("replaySessions", value(counters, AeronCounters.ARCHIVE_REPLAY_SESSION_COUNT_TYPE_ID));
        archive.put("totalWriteBytes", value(counters, AeronCounters.ARCHIVE_RECORDER_TOTAL_WRITE_BYTES_TYPE_ID));
        archive.put("maxCycleTimeNs", value(counters, AeronCounters.ARCHIVE_MAX_CYCLE_TIME_TYPE_ID));
        archive.put("cycleTimeThresholdExceeded",
            value(counters, AeronCounters.ARCHIVE_CYCLE_TIME_THRESHOLD_EXCEEDED_TYPE_ID));
        List<Map<String, Object>> recordings = new ArrayList<>();
        for (Counter counter : counters) {
            if (counter.typeId() == AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID) {
                Map<String, Object> recording = new LinkedHashMap<>();
                recording.put("counterId", counter.id());
                recording.put("label", counter.label());
                recording.put("position", counter.value());
                recordings.add(recording);
            }
        }
        archive.put("recordings", recordings);
        return archive;
    }

    /** The media driver's system counters, named by {@link SystemCounterDescriptor}. */
    public static List<Map<String, Object>> driver(List<Counter> counters) {
        List<Map<String, Object>> driver = new ArrayList<>();
        for (Counter counter : counters) {
            if (counter.typeId() == AeronCounters.DRIVER_SYSTEM_COUNTER_TYPE_ID) {
                SystemCounterDescriptor descriptor = systemCounter(counter.key());
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", counter.key());
                entry.put("name", descriptor != null ? descriptor.name() : "SYSTEM_COUNTER_" + counter.key());
                entry.put("label", counter.label());
                entry.put("value", counter.value());
                driver.add(entry);
            }
        }
        return driver;
    }

    /** Per-stream position and limit counters of publications, subscriptions, images and clients. */
    public static List<Map<String, Object>> streams(List<Counter> counters) {
        return counters.stream()
            .filter(counter -> counter.typeId() > AeronCounters.DRIVER_SYSTEM_COUNTER_TYPE_ID
                && counter.typeId() < AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID)
            .map(AeronStatView::toMap)
            .toList();
    }

    /**
     * What an operator should look at, most severe first: driver, service and archive errors are
     * critical; consensus module errors (which include cluster warnings), an open election, a
     * consensus module that is not active, lost data, timed-out clients and long duty-cycle stalls
     * are degraded; repaired loss, short sends and short stalls are notices.
     */
    public static List<Map<String, Object>> watch(Map<String, Object> cluster, Map<String, Object> archive,
                                                  List<Map<String, Object>> driver) {
        Map<String, Long> system = new HashMap<>();
        for (Map<String, Object> entry : driver) {
            system.put((String) entry.get("name"), (Long) entry.get("value"));
        }
        List<Map<String, Object>> watch = new ArrayList<>();
        count(watch, "driverErrors", "Driver errors", system.get(SystemCounterDescriptor.ERRORS.name()), CRITICAL,
            "Distinct errors are listed under Error log");
        count(watch, "clusterErrors", "Consensus module errors", (Long) cluster.get("errors"), DEGRADED,
            "Includes cluster warnings such as a leader heartbeat timeout; see Error log");
        count(watch, "serviceErrors", "Clustered service errors", (Long) cluster.get("serviceErrors"), CRITICAL,
            "Thrown by the validator's state machine while applying the log");
        count(watch, "archiveErrors", "Archive errors", (Long) archive.get("errors"), CRITICAL,
            "Recording or replay failed in the archive");

        Object election = cluster.get("electionState");
        if (election != null && !ElectionState.CLOSED.name().equals(election)) {
            watch.add(item("election", "Election in progress", election, DEGRADED,
                "Steady state is CLOSED; a state that persists means the election is stuck"));
        }
        Object moduleState = cluster.get("consensusModuleState");
        if (moduleState != null && !ConsensusModule.State.ACTIVE.name().equals(moduleState)) {
            boolean snapshot = ConsensusModule.State.SNAPSHOT.name().equals(moduleState);
            watch.add(item("consensusModuleState", "Consensus module not active", moduleState,
                snapshot ? NOTICE : DEGRADED,
                snapshot ? "Taking a snapshot; ingress resumes when every service has acked"
                    : "Ingress and timers are not being appended to the log"));
        }
        count(watch, "lossGapFills", "Loss gap fills", system.get(SystemCounterDescriptor.LOSS_GAP_FILLS.name()),
            DEGRADED, "Data was lost and the gap filled with padding");
        count(watch, "clientTimeouts", "Client timeouts", system.get(SystemCounterDescriptor.CLIENT_TIMEOUTS.name()),
            DEGRADED, "The driver dropped a client that stopped sending keepalives");
        count(watch, "clusterClientTimeouts", "Cluster session timeouts", (Long) cluster.get("clientTimeouts"),
            DEGRADED, "The cluster closed a client session that went quiet");
        count(watch, "naksSent", "NAKs sent", system.get(SystemCounterDescriptor.NAK_MESSAGES_SENT.name()), NOTICE,
            "Loss detected and repaired by retransmit");
        count(watch, "shortSends", "Short sends", system.get(SystemCounterDescriptor.SHORT_SENDS.name()), NOTICE,
            "The socket accepted fewer bytes than offered");

        stall(watch, "conductorStalls", "Conductor duty-cycle stalls",
            system.get(SystemCounterDescriptor.CONDUCTOR_CYCLE_TIME_THRESHOLD_EXCEEDED.name()),
            system.get(SystemCounterDescriptor.CONDUCTOR_MAX_CYCLE_TIME.name()));
        stall(watch, "senderStalls", "Sender duty-cycle stalls",
            system.get(SystemCounterDescriptor.SENDER_CYCLE_TIME_THRESHOLD_EXCEEDED.name()),
            system.get(SystemCounterDescriptor.SENDER_MAX_CYCLE_TIME.name()));
        stall(watch, "receiverStalls", "Receiver duty-cycle stalls",
            system.get(SystemCounterDescriptor.RECEIVER_CYCLE_TIME_THRESHOLD_EXCEEDED.name()),
            system.get(SystemCounterDescriptor.RECEIVER_MAX_CYCLE_TIME.name()));
        stall(watch, "clusterStalls", "Consensus module duty-cycle stalls",
            (Long) cluster.get("cycleTimeThresholdExceeded"), (Long) cluster.get("maxCycleTimeNs"));
        stall(watch, "serviceStalls", "Clustered service duty-cycle stalls",
            (Long) cluster.get("serviceCycleTimeThresholdExceeded"), (Long) cluster.get("serviceMaxCycleTimeNs"));
        stall(watch, "archiveStalls", "Archive duty-cycle stalls",
            (Long) archive.get("cycleTimeThresholdExceeded"), (Long) archive.get("maxCycleTimeNs"));

        List<String> order = List.of(CRITICAL, DEGRADED, NOTICE);
        watch.sort(Comparator.comparingInt(entry -> order.indexOf(entry.get("severity"))));
        return watch;
    }

    /** Terms and snapshots of {@code recording.log}, decoded from its bytes. */
    public static Map<String, Object> recordingLog(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        List<Map<String, Object>> terms = new ArrayList<>();
        List<Map<String, Object>> snapshots = new ArrayList<>();
        int offset = 0;
        while (offset + RecordingLog.ENDPOINT_OFFSET <= bytes.length) {
            int rawType = buffer.getInt(offset + RecordingLog.ENTRY_TYPE_OFFSET);
            int type = rawType & ~RecordingLog.ENTRY_TYPE_INVALID_FLAG;
            String endpoint = null;
            int length = RecordingLog.ENDPOINT_OFFSET;
            if (type == RecordingLog.ENTRY_TYPE_STANDBY_SNAPSHOT && offset + STANDBY_ENTRY_HEADER_LENGTH <= bytes.length) {
                int endpointLength = buffer.getInt(offset + RecordingLog.ENDPOINT_OFFSET);
                length = STANDBY_ENTRY_HEADER_LENGTH + endpointLength;
                endpoint = new String(bytes, offset + STANDBY_ENTRY_HEADER_LENGTH,
                    Math.max(0, Math.min(endpointLength, bytes.length - offset - STANDBY_ENTRY_HEADER_LENGTH)),
                    StandardCharsets.US_ASCII);
            }
            long logPosition = buffer.getLong(offset + RecordingLog.LOG_POSITION_OFFSET);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("leadershipTermId", buffer.getLong(offset + RecordingLog.LEADERSHIP_TERM_ID_OFFSET));
            entry.put("termBaseLogPosition", buffer.getLong(offset + RecordingLog.TERM_BASE_LOG_POSITION_OFFSET));
            entry.put("logPosition", logPosition < 0 ? null : logPosition);
            entry.put("timestamp", buffer.getLong(offset + RecordingLog.TIMESTAMP_OFFSET));
            entry.put("recordingId", buffer.getLong(offset + RecordingLog.RECORDING_ID_OFFSET));
            entry.put("valid", (rawType & RecordingLog.ENTRY_TYPE_INVALID_FLAG) == 0);
            if (type == RecordingLog.ENTRY_TYPE_TERM) {
                entry.put("open", logPosition < 0);
                terms.add(entry);
            } else {
                entry.put("serviceId", buffer.getInt(offset + RecordingLog.SERVICE_ID_OFFSET));
                entry.put("standby", type == RecordingLog.ENTRY_TYPE_STANDBY_SNAPSHOT);
                if (endpoint != null) {
                    entry.put("archiveEndpoint", endpoint);
                }
                snapshots.add(entry);
            }
            offset += BitUtil.align(length, RECORDING_LOG_ALIGNMENT);
        }
        Map<String, Object> log = new LinkedHashMap<>();
        log.put("terms", terms);
        log.put("snapshots", snapshots);
        return log;
    }

    /**
     * The distinct error logs of the media driver ({@code cnc.dat}), the consensus module
     * ({@code cluster-mark.dat}) and each clustered service ({@code cluster-mark-service-N.dat}),
     * newest first; {@code components} gives each log's count, or why it could not be read.
     */
    public static Map<String, Object> errors(File aeronDir, File clusterDir) {
        List<Map<String, Object>> entries = new ArrayList<>();
        Map<String, Object> components = new LinkedHashMap<>();
        readErrors(components, entries, "driver", new File(aeronDir, CncFileDescriptor.CNC_FILE),
            CommonContext::errorLogBuffer);
        readErrors(components, entries, "consensus module", new File(clusterDir, ClusterMarkFile.FILENAME),
            AeronStatView::markFileErrorBuffer);
        File[] serviceMarkFiles = clusterDir.listFiles((dir, name) -> name.startsWith(ClusterMarkFile.SERVICE_FILENAME_PREFIX)
            && name.endsWith(ClusterMarkFile.FILE_EXTENSION));
        if (serviceMarkFiles != null) {
            Arrays.sort(serviceMarkFiles);
            for (File file : serviceMarkFiles) {
                String name = file.getName();
                readErrors(components, entries, "service " + name.substring(ClusterMarkFile.SERVICE_FILENAME_PREFIX.length(),
                    name.length() - ClusterMarkFile.FILE_EXTENSION.length()), file, AeronStatView::markFileErrorBuffer);
            }
        }
        entries.sort(Comparator.comparingLong((Map<String, Object> entry) -> (Long) entry.get("lastObservationMs")).reversed());
        Map<String, Object> errors = new LinkedHashMap<>();
        errors.put("distinctCount", entries.size());
        errors.put("components", components);
        errors.put("entries", entries);
        return errors;
    }

    /** One distinct error log: each distinct error once, with its count. */
    public static List<Map<String, Object>> distinctErrors(AtomicBuffer errorBuffer, String component) {
        List<Map<String, Object>> entries = new ArrayList<>();
        ErrorLogReader.read(errorBuffer, (observationCount, firstTimestamp, lastTimestamp, encodedException) -> {
            String detail = encodedException.length() > MAX_ERROR_DETAIL_CHARS
                ? encodedException.substring(0, MAX_ERROR_DETAIL_CHARS) : encodedException;
            int lineEnd = detail.indexOf('\n');
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("component", component);
            entry.put("observationCount", observationCount);
            entry.put("firstObservationMs", firstTimestamp);
            entry.put("lastObservationMs", lastTimestamp);
            entry.put("message", (lineEnd < 0 ? detail : detail.substring(0, lineEnd)).trim());
            entry.put("detail", detail);
            entries.add(entry);
        });
        return entries;
    }

    /** The error log of a cluster mark file, where {@code ClusterMarkFile#errorBuffer()} finds it. */
    static AtomicBuffer markFileErrorBuffer(ByteBuffer markFile) {
        MarkFileHeaderDecoder header = new MarkFileHeaderDecoder()
            .wrapAndApplyHeader(new UnsafeBuffer(markFile), 0, new MessageHeaderDecoder());
        return new UnsafeBuffer(markFile, header.headerLength(), header.errorBufferLength());
    }

    private static void readErrors(Map<String, Object> components, List<Map<String, Object>> entries, String component,
                                   File file, Function<ByteBuffer, AtomicBuffer> errorLog) {
        Map<String, Object> read = section(() -> withMapped(file,
            buffer -> Map.of("entries", distinctErrors(errorLog.apply(buffer), component))));
        if (read.get("entries") instanceof List<?> found) {
            found.forEach(entry -> entries.add(asMap(entry)));
            components.put(component, found.size());
        } else {
            components.put(component, read);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    /** The driver's loss report: one row per stream and source that lost data. */
    public static Map<String, Object> lossReport(AtomicBuffer lossBuffer) {
        List<Map<String, Object>> entries = new ArrayList<>();
        LossReportReader.read(lossBuffer, (observationCount, totalBytesLost, firstObservationTime, lastObservationTime,
                                           sessionId, streamId, channel, source) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("observationCount", observationCount);
            entry.put("totalBytesLost", totalBytesLost);
            entry.put("firstObservationMs", firstObservationTime);
            entry.put("lastObservationMs", lastObservationTime);
            entry.put("sessionId", sessionId);
            entry.put("streamId", streamId);
            entry.put("channel", channel);
            entry.put("source", source);
            entries.add(entry);
        });
        return Map.of("entries", entries);
    }

    public static String typeName(int typeId) {
        return TYPE_NAMES.getOrDefault(typeId, "TYPE_" + typeId);
    }

    interface Reader {
        Map<String, Object> read() throws IOException;
    }

    static Map<String, Object> section(Reader reader) {
        try {
            return reader.read();
        } catch (Exception e) {
            String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return Map.of("unavailable", reason);
        }
    }

    private static Map<String, Object> withMapped(File file, Function<MappedByteBuffer, Map<String, Object>> read) {
        if (!file.isFile()) {
            throw new IllegalStateException("No " + file.getName() + " in " + file.getParent());
        }
        MappedByteBuffer buffer = IoUtil.mapExistingFile(file, FileChannel.MapMode.READ_ONLY, file.getName());
        try {
            return read.apply(buffer);
        } finally {
            IoUtil.unmap(buffer);
        }
    }

    private static Map<String, Object> toMap(Counter counter) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", counter.id());
        entry.put("typeId", counter.typeId());
        entry.put("type", typeName(counter.typeId()));
        entry.put("label", counter.label());
        entry.put("value", counter.value());
        if (counter.sessionId() != null) {
            entry.put("sessionId", counter.sessionId());
            entry.put("streamId", counter.streamId());
            entry.put("channel", counter.channel());
        }
        return entry;
    }

    private static Long value(List<Counter> counters, int typeId) {
        for (Counter counter : counters) {
            if (counter.typeId() == typeId) {
                return counter.value();
            }
        }
        return null;
    }

    private static String decode(List<Counter> counters, int typeId, LongFunction<? extends Enum<?>> decoder) {
        Long value = value(counters, typeId);
        if (value == null) {
            return null;
        }
        try {
            Enum<?> decoded = decoder.apply(value);
            return decoded != null ? decoded.name() : "UNKNOWN(" + value + ")";
        } catch (RuntimeException e) {
            return "UNKNOWN(" + value + ")";
        }
    }

    private static ClusterControl.ToggleState toggleState(long code) {
        for (ClusterControl.ToggleState state : ClusterControl.ToggleState.values()) {
            if (state.code() == code) {
                return state;
            }
        }
        return null;
    }

    private static SystemCounterDescriptor systemCounter(int id) {
        try {
            return SystemCounterDescriptor.get(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void count(List<Map<String, Object>> watch, String key, String label, Long value, String severity,
                              String reading) {
        if (value != null && value > 0) {
            watch.add(item(key, label, value, severity, reading));
        }
    }

    private static void stall(List<Map<String, Object>> watch, String key, String label, Long exceeded, Long maxNs) {
        if (exceeded == null || exceeded <= 0) {
            return;
        }
        boolean longStall = maxNs != null && maxNs >= CYCLE_STALL_DEGRADED_NS;
        Map<String, Object> entry = item(key, label, exceeded, longStall ? DEGRADED : NOTICE,
            "Cycles over the threshold since start; worst cycle " + (maxNs != null ? millis(maxNs) : "unknown")
                + (longStall ? ". Usually a paused JVM, GC or a sleeping host, not the network" : ""));
        entry.put("maxCycleTimeNs", maxNs);
        watch.add(entry);
    }

    private static Map<String, Object> item(String key, String label, Object value, String severity, String reading) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("key", key);
        entry.put("label", label);
        entry.put("value", value);
        entry.put("severity", severity);
        entry.put("reading", reading);
        return entry;
    }

    private static String millis(long nanos) {
        return nanos >= 1_000_000_000L
            ? String.format("%.2f s", nanos / 1e9)
            : String.format("%.1f ms", nanos / 1e6);
    }

    private static Map<Integer, String> typeNames() {
        Map<Integer, String> names = new HashMap<>();
        for (Field field : AeronCounters.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == int.class
                && field.getName().endsWith("_TYPE_ID")) {
                try {
                    names.putIfAbsent(field.getInt(null), field.getName().substring(0, field.getName().length() - "_TYPE_ID".length()));
                } catch (IllegalAccessException ignored) {
                    // public static fields are always readable
                }
            }
        }
        return Map.copyOf(names);
    }
}
