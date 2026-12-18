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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks leadership changes and delegates leader discovery notifications.
 */
public class AeronLeaderTracker {

    private static final int MAX_HISTORY_ENTRIES = 100;

    private final LeaderDiscoveryService leaderDiscoveryService;
    private final List<LeadershipChange> leadershipHistory = new CopyOnWriteArrayList<>();
    /** Role changes seen before Aeron cluster time existed; touched only on the clustered service thread. */
    private final List<LeadershipChange> awaitingClusterTime = new ArrayList<>();

    public AeronLeaderTracker(LeaderDiscoveryService leaderDiscoveryService) {
        this.leaderDiscoveryService = leaderDiscoveryService;
    }

    public void invalidateCache() {
        leaderDiscoveryService.invalidateCache();
    }

    public void notifyBecameLeader(int memberId) {
        leaderDiscoveryService.notifyBecameLeader(memberId);
    }

    public void notifyLostLeadership() {
        leaderDiscoveryService.notifyLostLeadership();
    }

    public void recordChange(LeadershipChange change) {
        leadershipHistory.add(change);
        if (leadershipHistory.size() > MAX_HISTORY_ENTRIES) {
            leadershipHistory.remove(0);
        }
    }

    /**
     * Records a role change observed on the clustered service thread. A change seen before any log entry carries
     * no cluster time yet, so it is held and recorded by {@link #onClusterTime} with the first known cluster time.
     */
    public void recordRoleChange(LeadershipChange change) {
        if (change.clusterTime <= 0L) {
            awaitingClusterTime.add(change);
            return;
        }
        onClusterTime(change.clusterTime);
        recordChange(change);
    }

    /** Called on the clustered service thread with each published cluster time. */
    public void onClusterTime(long clusterTime) {
        if (clusterTime <= 0L || awaitingClusterTime.isEmpty()) {
            return;
        }
        for (LeadershipChange held : awaitingClusterTime) {
            recordChange(new LeadershipChange(held.timestamp, clusterTime, held.newRole, held.previousRole,
                held.term, held.memberId, held.memberUrl));
        }
        awaitingClusterTime.clear();
    }

    public List<LeadershipChange> getLeadershipHistory(int limit) {
        List<LeadershipChange> result = new ArrayList<>(leadershipHistory);
        Collections.reverse(result);
        if (limit > 0 && result.size() > limit) {
            return result.subList(0, limit);
        }
        return result;
    }
}
