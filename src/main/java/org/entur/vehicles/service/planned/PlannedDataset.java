package org.entur.vehicles.service.planned;

import org.entur.vehicles.data.ClientRegex;
import org.entur.vehicles.data.VehicleModeEnumeration;
import org.entur.vehicles.data.model.Codespace;
import org.entur.vehicles.data.model.DatedServiceJourney;
import org.entur.vehicles.data.model.Line;
import org.entur.vehicles.data.model.Operator;
import org.entur.vehicles.data.model.PointsOnLink;
import org.entur.vehicles.data.model.Presentation;
import org.entur.vehicles.data.model.ServiceJourney;
import org.entur.vehicles.service.planned.PlannedDataSink.StopDestinationDisplay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One immutable snapshot of the planned data this service needs from the NeTEx export.
 * Built once per load by {@link Builder}; replaced wholesale on reload, never mutated.
 * <p>
 * The only mutable member is the per-pattern polyline cache, which is filled lazily on
 * first request and dies with the snapshot.
 */
public final class PlannedDataset {

    private static final Logger LOG = LoggerFactory.getLogger(PlannedDataset.class);

    public static final PlannedDataset EMPTY = new Builder().build();

    private final Map<String, Operator> operators;
    private final Map<String, Line> lines;
    private final Map<String, String> serviceJourneyPattern;
    private final Map<String, DatedJourneyRef> datedServiceJourneys;
    private final Map<String, String[]> patternLinks;
    private final Map<String, int[]> linkGeometry;
    private final Map<String, String> serviceJourneyLine;
    private final Map<String, VehicleModeEnumeration> lineTransportMode;
    /** Only journeys whose own TransportMode overrides their line's. */
    private final Map<String, VehicleModeEnumeration> serviceJourneyTransportMode;
    /** Line id -> service journey ids on it, sorted. Only lines the export declares. */
    private final Map<String, String[]> lineServiceJourneys;
    /** Line id -> the distinct journey patterns of its journeys, most vertices first. */
    private final Map<String, String[]> lineJourneyPatterns;
    /**
     * Journey pattern id -> its destination: the FrontText when it never changes along the
     * pattern (nearly all of them), else a {@link DestinationChanges}. Only patterns with one.
     */
    private final Map<String, Object> patternDestinations;
    private final List<Codespace> codespaces;
    private final ConcurrentHashMap<String, PointsOnLink> patternPolylines = new ConcurrentHashMap<>();
    private final Stats stats;

    private PlannedDataset(Map<String, Operator> operators,
                           Map<String, Line> lines,
                           Map<String, String> serviceJourneyPattern,
                           Map<String, DatedJourneyRef> datedServiceJourneys,
                           Map<String, String[]> patternLinks,
                           Map<String, int[]> linkGeometry,
                           Map<String, String> serviceJourneyLine,
                           Map<String, VehicleModeEnumeration> lineTransportMode,
                           Map<String, VehicleModeEnumeration> serviceJourneyTransportMode,
                           Map<String, String[]> lineServiceJourneys,
                           Map<String, String[]> lineJourneyPatterns,
                           Map<String, Object> patternDestinations,
                           List<Codespace> codespaces,
                           Stats stats) {
        this.operators = operators;
        this.lines = lines;
        this.serviceJourneyPattern = serviceJourneyPattern;
        this.datedServiceJourneys = datedServiceJourneys;
        this.patternLinks = patternLinks;
        this.linkGeometry = linkGeometry;
        this.serviceJourneyLine = serviceJourneyLine;
        this.lineTransportMode = lineTransportMode;
        this.serviceJourneyTransportMode = serviceJourneyTransportMode;
        this.lineServiceJourneys = lineServiceJourneys;
        this.lineJourneyPatterns = lineJourneyPatterns;
        this.patternDestinations = patternDestinations;
        this.codespaces = codespaces;
        this.stats = stats;
    }

    public Operator operator(String id) {
        return id == null ? null : operators.get(id);
    }

    public Line line(String id) {
        return id == null ? null : lines.get(id);
    }

    public boolean hasServiceJourney(String id) {
        return id != null && serviceJourneyPattern.containsKey(id);
    }

    /** The journey pattern id of a service journey, or null if unknown or unresolved. */
    public String journeyPatternOf(String serviceJourneyId) {
        return serviceJourneyId == null ? null : serviceJourneyPattern.get(serviceJourneyId);
    }

    public DatedJourneyRef datedServiceJourney(String id) {
        return id == null ? null : datedServiceJourneys.get(id);
    }

    public int serviceJourneyCount() {
        return serviceJourneyPattern.size();
    }

    public Stats stats() {
        return stats;
    }

    /** The line id a service journey runs on, or null if unknown. */
    public String lineOf(String serviceJourneyId) {
        return serviceJourneyId == null ? null : serviceJourneyLine.get(serviceJourneyId);
    }

    /**
     * The planned mode of a vehicle on this journey and line: the journey's own TransportMode,
     * else the mode of the line the journey runs on, else the reported line's. A known journey
     * outranks the reported line because it is the more specific planned object: a replacement
     * bus on its own bus line is still a bus when the producer reports the rail line it
     * replaces. Null when none of them has a mode this service can express.
     */
    public VehicleModeEnumeration transportModeOf(String serviceJourneyId, String lineId) {
        if (serviceJourneyId != null) {
            // Checked before the journey's line, so a journey mode dropped in build() for
            // repeating its line's resolves to the very same value one step later.
            VehicleModeEnumeration own = serviceJourneyTransportMode.get(serviceJourneyId);
            if (own != null) {
                return own;
            }
            String journeyLine = lineOf(serviceJourneyId);
            VehicleModeEnumeration journeyLineMode = journeyLine == null ? null : lineTransportMode.get(journeyLine);
            if (journeyLineMode != null) {
                return journeyLineMode;
            }
        }
        return lineId == null ? null : lineTransportMode.get(lineId);
    }

    /**
     * The FrontText of the destination display a service journey shows at the stop with the
     * given order in its journey pattern: the one set there or at the nearest stop before it,
     * else the pattern's first. With no order, the pattern's first. Null when the journey, its
     * pattern or any destination display on it is unknown.
     */
    public String destinationDisplayOf(String serviceJourneyId, Integer order) {
        String patternId = journeyPatternOf(serviceJourneyId);
        Object destination = patternId == null ? null : patternDestinations.get(patternId);
        if (destination instanceof DestinationChanges changes) {
            return changes.at(order);
        }
        return (String) destination;
    }

    /** Where the destination changes along a journey pattern: parallel arrays, ascending by stop order. */
    private record DestinationChanges(int[] orders, String[] frontTexts) {

        String at(Integer order) {
            int i = 0;
            if (order != null) {
                while (i + 1 < orders.length && orders[i + 1] <= order) {
                    i++;
                }
            }
            return frontTexts[i];
        }
    }

    /** Shared with every caller and never copied - callers must not mutate it. */
    private static final String[] NO_PATTERNS = new String[0];

    /**
     * The line's distinct journey patterns, most vertices first and ties by id, so the pattern a
     * line-level situation is drawn on is stable across reloads. Patterns without usable geometry
     * are already excluded, so a caller can slice each in turn without re-checking. Empty, never
     * null, for a line the export does not declare.
     * <p>
     * The returned array is shared; callers must treat it as read-only.
     */
    public String[] journeyPatternsOf(String lineId) {
        if (lineId == null) {
            return NO_PATTERNS;
        }
        String[] patterns = lineJourneyPatterns.get(lineId);
        return patterns != null ? patterns : NO_PATTERNS;
    }

    // ---- Catalogue: what the export declares, independent of live vehicles. Filters keep
    // ---- the regex semantics of the old vehicle-backed resolvers (ObjectRef.matches);
    // ---- results are sorted by ref.

    /** All lines, or those whose codespace matches the given codespace pattern. */
    public List<Line> lines(String codespaceId) {
        ClientRegex codespace = ClientRegex.compile("codespaceId", codespaceId);
        List<Line> result = new ArrayList<>();
        for (Line line : lines.values()) {
            if (codespace == null || codespace.matches(codespaceOf(line.getLineRef()))) {
                result.add(line);
            }
        }
        result.sort(Comparator.comparing(Line::getLineRef));
        return result;
    }

    /** All operators, or those whose codespace matches the given codespace pattern. */
    public List<Operator> operators(String codespaceId) {
        ClientRegex codespace = ClientRegex.compile("codespaceId", codespaceId);
        List<Operator> result = new ArrayList<>();
        for (Operator operator : operators.values()) {
            if (codespace == null || codespace.matches(codespaceOf(operator.getOperatorRef()))) {
                result.add(operator);
            }
        }
        result.sort(Comparator.comparing(Operator::getOperatorRef));
        return result;
    }

    /** Every codespace that declares a line or an operator, sorted. */
    public List<Codespace> codespaces() {
        return codespaces;
    }

    /**
     * Ids of the service journeys on lines matching {@code lineRef} and/or whose codespace
     * matches {@code codespaceId}; both null yields every journey on a declared line.
     * Journeys whose line the export does not declare are not part of the catalogue.
     */
    public List<String> serviceJourneyIds(String lineRef, String codespaceId) {
        ClientRegex line = ClientRegex.compile("lineRef", lineRef);
        ClientRegex codespace = ClientRegex.compile("codespaceId", codespaceId);
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, String[]> e : lineServiceJourneys.entrySet()) {
            String lineId = e.getKey();
            if ((line == null || line.matches(lineId))
                    && (codespace == null || codespace.matches(codespaceOf(lineId)))) {
                result.addAll(Arrays.asList(e.getValue()));
            }
        }
        result.sort(Comparator.naturalOrder());
        return result;
    }

    /**
     * A light ServiceJourney (no geometry - resolve pointsOnLink lazily) for a service journey
     * id, or for a dated service journey id (then dated to its operating day). Null if the
     * export knows neither.
     */
    public ServiceJourney serviceJourney(String id) {
        if (id == null) {
            return null;
        }
        if (serviceJourneyPattern.containsKey(id)) {
            return new ServiceJourney(id);
        }
        DatedJourneyRef dated = datedServiceJourneys.get(id);
        if (dated != null && dated.serviceJourneyId() != null) {
            return new ServiceJourney(dated.serviceJourneyId(), dated.operatingDate());
        }
        return null;
    }

    /**
     * The light ServiceJourneys for the given service journey ids or dated service journey ids
     * (see {@link #serviceJourney(String)}), in request order, duplicates collapsed and unknown
     * ids skipped. A non-null {@code lineRef} / {@code codespaceId} (regex) keeps only journeys on
     * a matching line - a journey without a known line matches neither.
     */
    public List<ServiceJourney> serviceJourneys(Collection<String> ids, String lineRef, String codespaceId) {
        ClientRegex line = ClientRegex.compile("lineRef", lineRef);
        ClientRegex codespace = ClientRegex.compile("codespaceId", codespaceId);
        List<ServiceJourney> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            ServiceJourney serviceJourney = serviceJourney(id);
            if (serviceJourney == null || !seen.add(serviceJourney.getId())) {
                continue;
            }
            if (line != null || codespace != null) {
                String lineId = lineOf(serviceJourney.getId());
                if (lineId == null
                        || (line != null && !line.matches(lineId))
                        || (codespace != null && !codespace.matches(codespaceOf(lineId)))) {
                    continue;
                }
            }
            result.add(serviceJourney);
        }
        return result;
    }

    /**
     * The DatedServiceJourneys for the given dated service journey ids, each with its operating
     * day and a light ServiceJourney dated to it (geometry resolves lazily). Request order is
     * kept, duplicates collapse, ids the export does not know (including plain service journey
     * ids) are skipped.
     */
    public List<DatedServiceJourney> datedServiceJourneys(Collection<String> ids) {
        List<DatedServiceJourney> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            DatedJourneyRef ref = datedServiceJourney(id);
            if (ref == null || ref.serviceJourneyId() == null || !seen.add(id)) {
                continue;
            }
            DatedServiceJourney dated = new DatedServiceJourney(id, new ServiceJourney(ref.serviceJourneyId(), ref.operatingDate()));
            dated.setOperatingDay(ref.operatingDate());
            result.add(dated);
        }
        return result;
    }

    /** The codespace prefix of a NeTEx id ("RUT:Line:1" -> "RUT"); the whole id if it has no colon. */
    static String codespaceOf(String id) {
        int colon = id.indexOf(':');
        return colon < 0 ? id : id.substring(0, colon);
    }

    /** Marker for "computed, and there is nothing" - ConcurrentHashMap cannot store null. */
    private static final PointsOnLink NO_GEOMETRY = new PointsOnLink();

    /**
     * The encoded route geometry of a journey pattern, stitched from its service links on
     * first request and cached for the life of this snapshot. Null when the pattern is
     * unknown or none of its links carry geometry.
     * <p>
     * The returned instance is shared by every ServiceJourney on this pattern and by the
     * cache; callers must treat it as read-only.
     */
    public PointsOnLink pointsOnLink(String journeyPatternId) {
        if (journeyPatternId == null || !patternLinks.containsKey(journeyPatternId)) {
            return null;
        }
        PointsOnLink result = patternPolylines.computeIfAbsent(journeyPatternId, this::buildPointsOnLink);
        return result == NO_GEOMETRY ? null : result;
    }

    /**
     * The route geometry of a journey pattern as interleaved lat/lon microdegrees, stitched
     * from its service links. Empty when the pattern is unknown or none of its links carry
     * geometry; never null.
     * <p>
     * Deliberately not cached: this is built per request on the situation path, which is rare
     * next to ingestion, and caching the arrays alongside the encoded strings in
     * {@code patternPolylines} would double that memory for no steady-state gain.
     */
    public int[] stitchedGeometry(String journeyPatternId) {
        if (journeyPatternId == null) {
            return new int[0];
        }
        String[] linkIds = patternLinks.get(journeyPatternId);
        if (linkIds == null) {
            return new int[0];
        }
        List<int[]> geometries = new ArrayList<>(linkIds.length);
        for (String linkId : linkIds) {
            int[] geometry = linkGeometry.get(linkId);
            if (geometry != null && geometry.length > 0) {
                geometries.add(geometry);
            }
        }
        return Polyline.stitch(geometries);
    }

    private PointsOnLink buildPointsOnLink(String journeyPatternId) {
        int[] stitched = stitchedGeometry(journeyPatternId);
        if (stitched.length == 0) {
            return NO_GEOMETRY;
        }
        PointsOnLink pointsOnLink = new PointsOnLink();
        pointsOnLink.setLength(stitched.length / 2);
        pointsOnLink.setPoints(Polyline.encode(stitched));
        return pointsOnLink;
    }

    /**
     * Counts from one load. The unresolved counters are the summary of dangling refs found
     * while building - they are logged, never thrown.
     */
    public record Stats(int operators,
                        int lines,
                        int serviceJourneys,
                        int datedServiceJourneys,
                        int journeyPatterns,
                        int serviceLinks,
                        int duplicateIds,
                        int unresolvedPatternRefs,
                        int unresolvedLinkRefs,
                        int unresolvedServiceJourneyRefs,
                        int unresolvedOperatingDayRefs,
                        int unresolvedLineRefs,
                        int destinationDisplays,
                        int unresolvedDestinationDisplayRefs) {
    }

    /**
     * Collects raw refs from any number of files in any order and resolves them once in
     * {@link #build()}. Not thread-safe; one builder per load, driven by one thread.
     */
    public static final class Builder implements PlannedDataSink {

        private final Map<String, OperatorRecord> operators = new HashMap<>();
        private final Map<String, LineRecord> lines = new HashMap<>();
        private final Map<String, ServiceJourneyRecord> serviceJourneys = new HashMap<>();
        /** Their refs unresolved until build(). */
        private final Map<String, DatedServiceJourneyRecord> rawDatedServiceJourneys = new HashMap<>();
        private final Map<String, JourneyPatternRecord> journeyPatterns = new HashMap<>();
        private final Map<String, ServiceLinkRecord> serviceLinks = new HashMap<>();
        private final Map<String, OperatingDayRecord> operatingDays = new HashMap<>();
        private final Map<String, DestinationDisplayRecord> destinationDisplays = new HashMap<>();
        private int duplicateIds = 0;

        public Builder addOperator(String id, String name) {
            return addOperator(new OperatorRecord(id, name));
        }

        @Override
        public Builder addOperator(OperatorRecord operator) {
            countDuplicate(operators.put(operator.id(), operator));
            return this;
        }

        /** A line that publishes no colours and no transport mode. */
        public Builder addLine(String id, String name, String publicCode) {
            return addLine(new LineRecord(id, name, publicCode, null, null, null));
        }

        @Override
        public Builder addLine(LineRecord line) {
            countDuplicate(lines.put(line.id(), line));
            return this;
        }

        /** @param geometry interleaved lat/lon microdegrees; null when the link has no gis:posList */
        public Builder addServiceLink(String id, int[] geometry) {
            return addServiceLink(new ServiceLinkRecord(id, geometry));
        }

        @Override
        public Builder addServiceLink(ServiceLinkRecord link) {
            countDuplicate(serviceLinks.put(link.id(), link));
            return this;
        }

        /** A journey pattern that sets no destination display. */
        public Builder addJourneyPattern(String id, List<String> serviceLinkIds) {
            return addJourneyPattern(id, serviceLinkIds, List.of());
        }

        public Builder addJourneyPattern(String id, List<String> serviceLinkIds, List<StopDestinationDisplay> destinationDisplays) {
            return addJourneyPattern(new JourneyPatternRecord(id, serviceLinkIds.toArray(new String[0]),
                    destinationDisplays.toArray(new StopDestinationDisplay[0])));
        }

        @Override
        public Builder addJourneyPattern(JourneyPatternRecord pattern) {
            countDuplicate(journeyPatterns.put(pattern.id(), pattern));
            return this;
        }

        public Builder addDestinationDisplay(String id, String frontText) {
            return addDestinationDisplay(new DestinationDisplayRecord(id, frontText));
        }

        @Override
        public Builder addDestinationDisplay(DestinationDisplayRecord display) {
            countDuplicate(destinationDisplays.put(display.id(), display));
            return this;
        }

        public Builder addServiceJourney(String id, String journeyPatternId) {
            return addServiceJourney(id, journeyPatternId, null);
        }

        /** A journey that sets no transport mode of its own. */
        public Builder addServiceJourney(String id, String journeyPatternId, String lineId) {
            return addServiceJourney(new ServiceJourneyRecord(id, journeyPatternId, lineId, null));
        }

        /** A later declaration of the same id replaces an earlier one, absent fields included. */
        @Override
        public Builder addServiceJourney(ServiceJourneyRecord journey) {
            countDuplicate(serviceJourneys.put(journey.id(), journey));
            return this;
        }

        public Builder addDatedServiceJourney(String id, String serviceJourneyId, String operatingDayId) {
            return addDatedServiceJourney(new DatedServiceJourneyRecord(id, serviceJourneyId, operatingDayId));
        }

        @Override
        public Builder addDatedServiceJourney(DatedServiceJourneyRecord dated) {
            countDuplicate(rawDatedServiceJourneys.put(dated.id(), dated));
            return this;
        }

        public Builder addOperatingDay(String id, String calendarDate) {
            return addOperatingDay(new OperatingDayRecord(id, calendarDate));
        }

        @Override
        public Builder addOperatingDay(OperatingDayRecord day) {
            countDuplicate(operatingDays.put(day.id(), day));
            return this;
        }

        private void countDuplicate(Object previous) {
            if (previous != null) {
                duplicateIds++;
            }
        }

        /**
         * Sets the duplicate-id count reported in {@link Stats} without recounting.
         * A snapshot replay hands the builder maps that have already collapsed duplicates,
         * so {@link Stats#duplicateIds()} must be seeded from the original parse instead of
         * being (re)derived from {@code countDuplicate}.
         */
        @Override
        public void seedDuplicateIds(int duplicateIds) {
            this.duplicateIds = duplicateIds;
        }

        // ---- Package-private, unmodifiable views of the builder's collected state, for the
        // ---- snapshot writer. Views, not copies: these maps can hold millions of entries and
        // ---- a defensive copy would double the peak heap during a snapshot write.

        Map<String, OperatorRecord> operators() {
            return Collections.unmodifiableMap(operators);
        }

        Map<String, LineRecord> lines() {
            return Collections.unmodifiableMap(lines);
        }

        Map<String, OperatingDayRecord> operatingDays() {
            return Collections.unmodifiableMap(operatingDays);
        }

        Map<String, ServiceLinkRecord> serviceLinks() {
            return Collections.unmodifiableMap(serviceLinks);
        }

        Map<String, JourneyPatternRecord> journeyPatterns() {
            return Collections.unmodifiableMap(journeyPatterns);
        }

        Map<String, ServiceJourneyRecord> serviceJourneys() {
            return Collections.unmodifiableMap(serviceJourneys);
        }

        Map<String, DestinationDisplayRecord> destinationDisplays() {
            return Collections.unmodifiableMap(destinationDisplays);
        }

        Map<String, DatedServiceJourneyRecord> rawDatedServiceJourneys() {
            return Collections.unmodifiableMap(rawDatedServiceJourneys);
        }

        /** The duplicate-id count collected so far, mirroring {@link Stats#duplicateIds()} without requiring a full {@link #build()}. */
        int duplicateIds() {
            return duplicateIds;
        }

        public PlannedDataset build() {
            Map<String, int[]> linkGeometry = new HashMap<>(serviceLinks.size() * 4 / 3 + 1);
            for (ServiceLinkRecord link : serviceLinks.values()) {
                linkGeometry.put(link.id(), link.geometry());
            }
            Map<String, String[]> patternLinks = new HashMap<>(journeyPatterns.size() * 4 / 3 + 1);
            // Only patterns with at least one display ref.
            Map<String, StopDestinationDisplay[]> patternDestinationDisplays = new HashMap<>();
            for (JourneyPatternRecord pattern : journeyPatterns.values()) {
                patternLinks.put(pattern.id(), pattern.serviceLinkIds());
                if (pattern.destinationDisplays().length > 0) {
                    patternDestinationDisplays.put(pattern.id(), pattern.destinationDisplays());
                }
            }
            int journeyCapacity = serviceJourneys.size() * 4 / 3 + 1;
            Map<String, String> serviceJourneyPattern = new HashMap<>(journeyCapacity);
            Map<String, String> serviceJourneyLine = new HashMap<>(journeyCapacity);
            Map<String, String> serviceJourneyTransportMode = new HashMap<>();
            for (ServiceJourneyRecord journey : serviceJourneys.values()) {
                // Map.copyOf below rejects null values; "" is never a real pattern id, so it
                // still counts as unresolved.
                String patternId = journey.journeyPatternId();
                serviceJourneyPattern.put(journey.id(), patternId == null ? "" : patternId);
                if (journey.lineId() != null) {
                    serviceJourneyLine.put(journey.id(), journey.lineId());
                }
                if (journey.transportMode() != null) {
                    serviceJourneyTransportMode.put(journey.id(), journey.transportMode());
                }
            }

            // Canonicalise duplicate id Strings: every ref string comes fresh from the XML
            // reader, so the same logical id declared once (e.g. a JourneyPattern) but
            // referenced many times (e.g. from every ServiceJourney on it) is otherwise a
            // distinct String instance per occurrence. Map each declared id to itself, then
            // swap every referencing value through that map so all occurrences of one id
            // share a single String instance.
            Map<String, String> canonSj = new HashMap<>(serviceJourneyPattern.size());
            for (String id : serviceJourneyPattern.keySet()) {
                canonSj.put(id, id);
            }
            Map<String, String> canonPattern = new HashMap<>(patternLinks.size());
            for (String id : patternLinks.keySet()) {
                canonPattern.put(id, id);
            }
            Map<String, String> canonLink = new HashMap<>(linkGeometry.size());
            for (String id : linkGeometry.keySet()) {
                canonLink.put(id, id);
            }

            serviceJourneyPattern.replaceAll((sj, patternId) -> canonPattern.getOrDefault(patternId, patternId));
            patternLinks.replaceAll((patternId, links) -> {
                // Copied only on the first ref that is not already the shared instance: a
                // snapshot replay's refs all are, and the array is shared with the record.
                String[] canonicalised = null;
                for (int i = 0; i < links.length; i++) {
                    String canonical = canonLink.getOrDefault(links[i], links[i]);
                    if (canonical != links[i]) {
                        if (canonicalised == null) {
                            canonicalised = links.clone();
                        }
                        canonicalised[i] = canonical;
                    }
                }
                return canonicalised == null ? links : canonicalised;
            });

            Map<String, String> canonLine = new HashMap<>(lines.size());
            for (String id : lines.keySet()) {
                canonLine.put(id, id);
            }
            int unresolvedLineRefs = 0;
            Map<String, List<String>> journeysByLine = new HashMap<>();
            for (Map.Entry<String, String> e : serviceJourneyLine.entrySet()) {
                String lineId = canonLine.get(e.getValue());
                if (lineId == null) {
                    unresolvedLineRefs++;
                    continue;
                }
                e.setValue(lineId);
                journeysByLine.computeIfAbsent(lineId, k -> new ArrayList<>()).add(e.getKey());
            }

            // Hand the shared instances back to the records: a load keeps the builder until it
            // returns, and records holding the parser's own copy of every ref would keep those
            // alive next to the dataset's shared ones. A record whose refs already are the
            // shared instances, as after a snapshot replay, is kept rather than copied.
            journeyPatterns.replaceAll((id, pattern) -> {
                String[] links = patternLinks.get(id);
                return links == pattern.serviceLinkIds() ? pattern
                        : new JourneyPatternRecord(id, links, pattern.destinationDisplays());
            });
            serviceJourneys.replaceAll((id, journey) -> {
                String patternId = serviceJourneyPattern.get(id);
                if (patternId.isEmpty()) {
                    patternId = null;
                }
                String lineId = serviceJourneyLine.get(id);
                return patternId == journey.journeyPatternId() && lineId == journey.lineId() ? journey
                        : new ServiceJourneyRecord(id, patternId, lineId, journey.transportMode());
            });
            Map<String, String[]> lineServiceJourneys = new HashMap<>(journeysByLine.size());
            for (Map.Entry<String, List<String>> e : journeysByLine.entrySet()) {
                String[] ids = e.getValue().toArray(new String[0]);
                Arrays.sort(ids);
                lineServiceJourneys.put(e.getKey(), ids);
            }

            // Vertex count per pattern, summed from its links rather than stitched: ordering only
            // needs the size of the shape, and stitching every pattern at build time would cost
            // an array copy per pattern for a number we can add up.
            Map<String, Integer> patternVertices = new HashMap<>(patternLinks.size());
            for (Map.Entry<String, String[]> e : patternLinks.entrySet()) {
                int vertices = 0;
                for (String linkId : e.getValue()) {
                    int[] geometry = linkGeometry.get(linkId);
                    if (geometry != null) {
                        vertices += geometry.length / 2;
                    }
                }
                patternVertices.put(e.getKey(), vertices);
            }

            // A line's shape is the shape of its journeys' patterns. Ordered by vertex count
            // descending so the most complete variant is the representative, ties by id so a
            // reload does not silently move the representative around.
            Comparator<String> byShapeThenId = Comparator
                    .comparingInt((String patternId) -> patternVertices.getOrDefault(patternId, 0))
                    .reversed()
                    .thenComparing(Comparator.naturalOrder());
            Map<String, String[]> lineJourneyPatterns = new HashMap<>(journeysByLine.size());
            int linesWithoutGeometry = 0;
            for (Map.Entry<String, List<String>> e : journeysByLine.entrySet()) {
                TreeSet<String> patterns = new TreeSet<>(byShapeThenId);
                for (String serviceJourneyId : e.getValue()) {
                    String patternId = serviceJourneyPattern.get(serviceJourneyId);
                    // "" is the builder's marker for a journey whose JourneyPatternRef was absent;
                    // a zero vertex count is a pattern that can never yield a span.
                    if (patternId != null && !patternId.isEmpty()
                            && patternVertices.getOrDefault(patternId, 0) > 0) {
                        patterns.add(patternId);
                    }
                }
                if (patterns.isEmpty()) {
                    linesWithoutGeometry++;
                } else {
                    lineJourneyPatterns.put(e.getKey(), patterns.toArray(new String[0]));
                }
            }
            if (linesWithoutGeometry > 0) {
                LOG.info("Planned data: {} of {} lines with journeys have no journey pattern with "
                        + "geometry - line-level situations on them resolve no polyline.",
                        linesWithoutGeometry, journeysByLine.size());
            }

            TreeSet<String> codespaceIds = new TreeSet<>();
            for (String id : lines.keySet()) {
                codespaceIds.add(codespaceOf(id));
            }
            for (String id : operators.keySet()) {
                codespaceIds.add(codespaceOf(id));
            }
            List<Codespace> codespaces = new ArrayList<>(codespaceIds.size());
            for (String id : codespaceIds) {
                codespaces.add(Codespace.getCodespace(id));
            }

            int unresolvedPatternRefs = 0;
            int unresolvedLinkRefs = 0;
            int unresolvedServiceJourneyRefs = 0;
            int unresolvedOperatingDayRefs = 0;

            // SJ -> pattern: keep the SJ (it is a known id) but count a dangling pattern ref.
            // The entry is kept as-is so journeyPatternOf still returns the (unresolvable) id;
            // pointsOnLink handles an unknown pattern by returning null.
            for (String patternId : serviceJourneyPattern.values()) {
                if (patternId == null || !patternLinks.containsKey(patternId)) {
                    unresolvedPatternRefs++;
                }
            }

            for (String[] links : patternLinks.values()) {
                for (String linkId : links) {
                    if (!linkGeometry.containsKey(linkId)) {
                        unresolvedLinkRefs++;
                    }
                }
            }

            Map<String, DatedJourneyRef> datedServiceJourneys = new HashMap<>(rawDatedServiceJourneys.size());
            for (Map.Entry<String, DatedServiceJourneyRecord> e : rawDatedServiceJourneys.entrySet()) {
                DatedServiceJourneyRecord raw = e.getValue();
                String serviceJourneyId = canonSj.getOrDefault(raw.serviceJourneyId(), raw.serviceJourneyId());
                if (serviceJourneyId == null || !serviceJourneyPattern.containsKey(serviceJourneyId)) {
                    unresolvedServiceJourneyRefs++;
                }
                OperatingDayRecord day = raw.operatingDayId() == null ? null : operatingDays.get(raw.operatingDayId());
                String date = day == null ? null : day.calendarDate();
                if (date == null) {
                    unresolvedOperatingDayRefs++;
                }
                datedServiceJourneys.put(e.getKey(), new DatedJourneyRef(serviceJourneyId, date));
            }

            Map<String, Operator> operatorModels = new HashMap<>(operators.size() * 2);
            for (OperatorRecord record : operators.values()) {
                Operator operator = new Operator(record.id());
                operator.setName(record.name());
                operatorModels.put(record.id(), operator);
            }

            Map<String, Line> lineModels = new HashMap<>(lines.size() * 2);
            Map<String, String> lineTransportMode = new HashMap<>();
            for (LineRecord record : lines.values()) {
                Line line = new Line(record.id(), record.name());
                line.setPublicCode(record.publicCode());
                line.setPresentation(Presentation.of(record.colour(), record.textColour()));
                lineModels.put(record.id(), line);
                if (record.transportMode() != null) {
                    lineTransportMode.put(record.id(), record.transportMode());
                }
            }
            Map<String, VehicleModeEnumeration> lineModes = toVehicleModes(lineTransportMode);
            // Kept only where the journey's mode differs from its own line's: a producer that
            // repeats the line's mode on every journey would otherwise fill this map with
            // hundreds of thousands of entries. Lossless, because transportModeOf consults the
            // journey's own line right after this map, before any reported line.
            Map<String, VehicleModeEnumeration> journeyModes = toVehicleModes(serviceJourneyTransportMode);
            journeyModes.entrySet().removeIf(e -> {
                String lineId = serviceJourneyLine.get(e.getKey());
                return lineId != null && e.getValue() == lineModes.get(lineId);
            });
            if (!serviceJourneyTransportMode.isEmpty()) {
                LOG.info("Planned data: {} of {} service journeys set their own transport mode, {} differ from their line's.",
                        serviceJourneyTransportMode.size(), serviceJourneyPattern.size(), journeyModes.size());
            }

            int unresolvedDestinationDisplayRefs = 0;
            Map<String, Object> patternDestinations = new HashMap<>(patternDestinationDisplays.size() * 2);
            for (Map.Entry<String, StopDestinationDisplay[]> e : patternDestinationDisplays.entrySet()) {
                List<StopDestinationDisplay> resolved = new ArrayList<>(e.getValue().length);
                List<String> frontTexts = new ArrayList<>(e.getValue().length);
                for (StopDestinationDisplay display : e.getValue()) {
                    DestinationDisplayRecord declared = destinationDisplays.get(display.destinationDisplayId());
                    String frontText = declared == null ? null : declared.frontText();
                    if (frontText == null) {
                        // Dangling, or a display without text: the previous one stays in effect.
                        if (declared == null) {
                            unresolvedDestinationDisplayRefs++;
                        }
                        continue;
                    }
                    // Two displays with the same text are no change for someone reading it.
                    if (frontTexts.isEmpty() || !frontTexts.get(frontTexts.size() - 1).equals(frontText)) {
                        resolved.add(display);
                        frontTexts.add(frontText);
                    }
                }
                if (resolved.size() == 1) {
                    patternDestinations.put(e.getKey(), frontTexts.get(0));
                } else if (resolved.size() > 1) {
                    int[] orders = new int[resolved.size()];
                    for (int i = 0; i < orders.length; i++) {
                        orders[i] = resolved.get(i).order();
                    }
                    patternDestinations.put(e.getKey(), new DestinationChanges(orders, frontTexts.toArray(new String[0])));
                }
            }

            Stats stats = new Stats(
                    operators.size(), lines.size(), serviceJourneyPattern.size(), datedServiceJourneys.size(),
                    patternLinks.size(), linkGeometry.size(), duplicateIds,
                    unresolvedPatternRefs, unresolvedLinkRefs, unresolvedServiceJourneyRefs, unresolvedOperatingDayRefs,
                    unresolvedLineRefs, destinationDisplays.size(), unresolvedDestinationDisplayRefs);

            if (duplicateIds + unresolvedPatternRefs + unresolvedLinkRefs
                    + unresolvedServiceJourneyRefs + unresolvedOperatingDayRefs + unresolvedLineRefs
                    + unresolvedDestinationDisplayRefs > 0) {
                LOG.info("Planned data build summary: {}", stats);
            }

            return new PlannedDataset(
                    Map.copyOf(operatorModels),
                    Map.copyOf(lineModels),
                    Map.copyOf(serviceJourneyPattern),
                    Map.copyOf(datedServiceJourneys),
                    Map.copyOf(patternLinks),
                    Map.copyOf(linkGeometry),
                    Map.copyOf(serviceJourneyLine),
                    Map.copyOf(lineModes),
                    Map.copyOf(journeyModes),
                    Map.copyOf(lineServiceJourneys),
                    Map.copyOf(lineJourneyPatterns),
                    Map.copyOf(patternDestinations),
                    List.copyOf(codespaces),
                    stats);
        }

        /** Drops values with no {@link VehicleModeEnumeration} counterpart, so a lookup falls through past them. */
        private static Map<String, VehicleModeEnumeration> toVehicleModes(Map<String, String> transportModes) {
            Map<String, VehicleModeEnumeration> result = new HashMap<>(transportModes.size() * 2);
            for (Map.Entry<String, String> e : transportModes.entrySet()) {
                VehicleModeEnumeration mode = VehicleModeEnumeration.fromNetexTransportMode(e.getValue());
                if (mode != null) {
                    result.put(e.getKey(), mode);
                }
            }
            return result;
        }
    }
}
