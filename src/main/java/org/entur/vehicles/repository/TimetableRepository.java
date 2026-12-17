package org.entur.vehicles.repository;

import org.entur.avro.realtime.siri.model.EstimatedCallRecord;
import org.entur.avro.realtime.siri.model.EstimatedVehicleJourneyRecord;
import org.entur.avro.realtime.siri.model.RecordedCallRecord;
import org.entur.vehicles.data.EstimatedTimetableUpdate;
import org.entur.vehicles.data.OccupancyEnumeration;
import org.entur.vehicles.data.OccupancyStatus;
import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.data.VehicleModeEnumeration;
import org.entur.vehicles.data.model.Call;
import org.entur.vehicles.data.model.Codespace;
import org.entur.vehicles.data.model.DatedServiceJourney;
import org.entur.vehicles.data.model.Line;
import org.entur.vehicles.data.model.Operator;
import org.entur.vehicles.data.model.ServiceJourney;
import org.entur.vehicles.graphql.publishers.EstimatedTimetableUpdateRxPublisher;
import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.entur.vehicles.service.LineService;
import org.entur.vehicles.service.NSRService;
import org.entur.vehicles.service.OperatorService;
import org.entur.vehicles.service.ServiceJourneyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.List;

import static org.entur.vehicles.repository.helpers.Util.containsValues;
import static org.entur.vehicles.repository.helpers.Util.convert;

@Repository
public class TimetableRepository {

  private static final Logger LOG = LoggerFactory.getLogger(TimetableRepository.class);
  private final PrometheusMetricsService metricsService;

  private final AutoPurgingTimetableMap timetableMap;

  private final LineService lineService;

  private final ServiceJourneyService serviceJourneyService;
  private final NSRService nsrService;

  private final EstimatedTimetableUpdateRxPublisher publisher;

  private final long maxValidityInMinutes;

  public TimetableRepository(
          @Autowired PrometheusMetricsService metricsService,
          @Autowired LineService lineService,
          @Autowired ServiceJourneyService serviceJourneyService,
          @Autowired NSRService nsrService,
          @Autowired AutoPurgingTimetableMap timetableMap,
          @Value("${vehicle.updates.max.validity.minutes}") long maxValidityInMinutes,
          @Autowired EstimatedTimetableUpdateRxPublisher publisher) {
    this.metricsService = metricsService;
    this.lineService = lineService;
    this.serviceJourneyService = serviceJourneyService;
    this.nsrService = nsrService;
    this.timetableMap = timetableMap;
    this.maxValidityInMinutes = maxValidityInMinutes;
    this.publisher = publisher;
    this.publisher.setRepository(this);
  }

  public void addAll(List<EstimatedVehicleJourneyRecord> estimatedVehicleJourneyList) {
    for (EstimatedVehicleJourneyRecord estimatedVehicleJourney : estimatedVehicleJourneyList) {
      add(estimatedVehicleJourney);
    }
  }

  /**
   * The order of the stop the journey is at or heading for: its first estimated call, else its
   * last recorded call when it has no stops left, else null.
   */
  private static Integer nextStopOrder(EstimatedVehicleJourneyRecord journeyRecord) {
    if (containsValues(journeyRecord.getEstimatedCalls())) {
      return journeyRecord.getEstimatedCalls().get(0).getOrder();
    }
    if (containsValues(journeyRecord.getRecordedCalls())) {
      return journeyRecord.getRecordedCalls().get(journeyRecord.getRecordedCalls().size() - 1).getOrder();
    }
    return null;
  }

  /**
   * @return the stored timetable, or null when the update was dropped
   */
  public EstimatedTimetableUpdate add(EstimatedVehicleJourneyRecord journeyRecord) {
    try {

      final Codespace codespace = Codespace.getCodespace(journeyRecord.getDataSource().toString());

      String vehicleRef = null;
      if (journeyRecord.getVehicleRef() != null) {
        vehicleRef = journeyRecord.getVehicleRef().toString();
      }
      String lineRef = null;
      if (journeyRecord.getLineRef() != null) {
        lineRef = journeyRecord.getLineRef().toString();
      }

      String serviceJourneyId = null;
      String datedServiceJourneyId = null;
      String date = null;
      if (journeyRecord.getFramedVehicleJourneyRef() != null &&
              journeyRecord.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef() != null) {
        serviceJourneyId = journeyRecord.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef().toString();
        date = journeyRecord.getFramedVehicleJourneyRef().getDataFrameRef().toString();
      } else if (journeyRecord.getDatedVehicleJourneyRef() != null) {
        datedServiceJourneyId = journeyRecord.getDatedVehicleJourneyRef().toString();
      } else if (journeyRecord.getEstimatedVehicleJourneyCode() != null) {
        datedServiceJourneyId = journeyRecord.getEstimatedVehicleJourneyCode().toString();
      }

      // Keyed by journey alone: producers add or swap the VehicleRef as a journey progresses, and
      // an entry per vehicle would leave the earlier ones behind, stale, in subscription snapshots.
      // A ServiceJourney runs on many dates, so a framed ref also needs its operating date.
      final StorageKey key = new StorageKey(codespace, null, null, serviceJourneyId, datedServiceJourneyId, date);

      // Always a new object, never the stored one rebuilt in place: queries, subscriptions and the
      // situation republisher read stored timetables concurrently, and clearing and refilling a
      // live calls list made them throw ConcurrentModificationException (HTTP 500 on the
      // timetables query) or emit a journey with its calls missing. The put() below swaps the
      // finished object in, and ConcurrentHashMap publishes it safely to those readers.
      final EstimatedTimetableUpdate v = new EstimatedTimetableUpdate();
      v.setCodespace(codespace);

      v.setVehicleId(vehicleRef);

      if (lineRef != null) {
        v.setLine(lineService.getLine(lineRef));
      } else {
        v.setLine(Line.DEFAULT);
      }

      if (serviceJourneyId != null) {
        ServiceJourney serviceJourney = serviceJourneyService.getServiceJourney(serviceJourneyId);
        serviceJourney.setDate(date);
        v.setServiceJourney(serviceJourney);
      }
      if (datedServiceJourneyId != null) {
        DatedServiceJourney datedServiceJourney = serviceJourneyService.getDatedServiceJourney(datedServiceJourneyId);
        if (v.getServiceJourney() != null) {
          datedServiceJourney.setServiceJourney(v.getServiceJourney());
        }
        v.setDatedServiceJourney(datedServiceJourney);
      }

       if (journeyRecord.getRecordedAtTime() != null) {
        v.setLastUpdated(convert(journeyRecord.getRecordedAtTime()));
      } else {
        v.setLastUpdated(ZonedDateTime.now());
      }

      v.setMonitored(journeyRecord.getMonitored() != null ? journeyRecord.getMonitored():true);

      CharSequence operatorRef = journeyRecord.getOperatorRef();

      VehicleModeEnumeration mode = containsValues(journeyRecord.getVehicleModes())
              ? VehicleModeEnumeration.fromValue(journeyRecord.getVehicleModes().get(0).toString())
              : null;
      if (mode == null) {
        // getServiceJourney() is the dated journey's when there is one.
        String planned = v.getServiceJourney() != null ? v.getServiceJourney().getId() : null;
        mode = lineService.getTransportMode(planned, lineRef);
      }
      v.setMode(mode != null ? mode : VehicleModeEnumeration.BUS);

      if (operatorRef != null) {
        v.setOperator(OperatorService.getOperator(operatorRef.toString()));
      }else {
        v.setOperator(Operator.DEFAULT);
      }

      if (journeyRecord.getDirectionRef() != null) {
        v.setDirection( journeyRecord.getDirectionRef().toString());
      }

      if (containsValues(journeyRecord.getOriginNames())) {
        v.setOriginName(journeyRecord.getOriginNames().get(0).getValue().toString());
      }

      if (journeyRecord.getOriginRef() != null) {
        v.setOriginRef(journeyRecord.getOriginRef().toString());
      }

      if (containsValues(journeyRecord.getDestinationNames())) {
        v.setDestinationName(journeyRecord.getDestinationNames().get(0).getValue().toString());
      } else if (v.getServiceJourney() != null) {
        // Optional in SIRI ET; fall back to what NeTEx plans for the journey's next stop.
        String destination = serviceJourneyService.getDestinationDisplay(v.getServiceJourney().getId(), nextStopOrder(journeyRecord));
        if (destination != null) {
          v.setDestinationName(destination);
        }
      }

      if (journeyRecord.getDestinationRef() != null) {
        v.setDestinationRef(journeyRecord.getDestinationRef().toString());
      }

      if (journeyRecord.getOccupancy() != null) {
        v.setOccupancy(OccupancyEnumeration.fromValue(journeyRecord.getOccupancy().toString()));
        v.setOccupancyStatus(OccupancyStatus.fromValue(journeyRecord.getOccupancy().toString()));
      } else {
        v.setOccupancy(OccupancyEnumeration.UNKNOWN);
        v.setOccupancyStatus(OccupancyStatus.noData);
      }

      if (journeyRecord.getRecordedCalls() != null && !journeyRecord.getRecordedCalls().isEmpty()) {
        for (RecordedCallRecord call : journeyRecord.getRecordedCalls()) {
          Call c = new Call();
          c.setStopPoint(nsrService.getStop(call.getStopPointRef().toString()));
          c.setOrder(call.getOrder() != null ? call.getOrder() : 0);
          if (call.getOccupancy() != null) {
              c.setOccupancyStatus(OccupancyStatus.fromValue(call.getOccupancy().toString()));
          }

          c.parseAimedArrivalTime(call.getAimedArrivalTime());
          c.parseAimedDepartureTime(call.getAimedDepartureTime());

          c.parseExpectedArrivalTime(call.getExpectedArrivalTime());
          c.parseExpectedDepartureTime(call.getExpectedDepartureTime());
          c.parseActualArrivalTime(call.getActualArrivalTime());
          c.parseActualDepartureTime(call.getActualDepartureTime());

          if (call.getArrivalBoardingActivity() != null) {
            c.setArrivalBoardingActivity(call.getArrivalBoardingActivity().toString());
          }
          if (call.getDepartureBoardingActivity() != null) {
            c.setDepartureBoardingActivity(call.getDepartureBoardingActivity().toString());
          }
          c.setCancellation(call.getCancellation() != null && call.getCancellation());
          c.setCallType(EstimatedTimetableUpdate.CallType.RECORDED);
          v.addCall(c);
        }
      }

      if (journeyRecord.getEstimatedCalls() != null && !journeyRecord.getEstimatedCalls().isEmpty()) {

        for (EstimatedCallRecord call : journeyRecord.getEstimatedCalls()) {
          Call c = new Call();
          c.setStopPoint(nsrService.getStop(call.getStopPointRef().toString()));
          c.setOrder(call.getOrder() != null ? call.getOrder() : 0);

          if (call.getOccupancy() != null) {
              c.setOccupancyStatus(OccupancyStatus.fromValue(call.getOccupancy().toString()));
          }

          c.parseAimedArrivalTime(call.getAimedArrivalTime());
          c.parseAimedDepartureTime(call.getAimedDepartureTime());

          c.parseExpectedArrivalTime(call.getExpectedArrivalTime());
          c.parseExpectedDepartureTime(call.getExpectedDepartureTime());

          c.setCancellation(call.getCancellation() != null && call.getCancellation());

          if (call.getArrivalBoardingActivity() != null) {
            c.setArrivalBoardingActivity(call.getArrivalBoardingActivity().toString());
          }
          if (call.getDepartureBoardingActivity() != null) {
            c.setDepartureBoardingActivity(call.getDepartureBoardingActivity().toString());
          }

          c.setCallType(EstimatedTimetableUpdate.CallType.ESTIMATED);

          v.addCall(c);
        }
      }

      v.setExpiration(calculateExpiration(v.getCalls()));

      timetableMap.put(key, v);
      publisher.publishUpdate(v);

      metricsService.markTimetableUpdate(1, v.getCodespace());
      return v;
    }
    catch (RuntimeException e) {
      LOG.warn("Update ignored.", e);
      metricsService.markDropped(PrometheusMetricsService.TYPE_TIMETABLE, "mapping_error", 1);
      return null;
    }
  }

  private ZonedDateTime calculateExpiration(List<Call> calls) {
    if (calls != null && !calls.isEmpty()) {
      Call last = calls.get(calls.size() - 1);
      if (last != null) {
        if (last.getActualDepartureTime() != null) {
          return last.getActualDepartureTime();
        }
        if (last.getActualArrivalTime() != null) {
          return last.getActualArrivalTime();
        }
        if (last.getExpectedDepartureTime() != null) {
          return last.getExpectedDepartureTime();
        }
        if (last.getExpectedArrivalTime() != null) {
          return last.getExpectedArrivalTime();
        }
        if (last.getAimedDepartureTime() != null) {
          return last.getAimedDepartureTime();
        }
        if (last.getAimedArrivalTime() != null) {
            return last.getAimedArrivalTime();
        }
      }
    }
    return ZonedDateTime.now().plus(Duration.ofMinutes(maxValidityInMinutes));
  }

  public Collection<EstimatedTimetableUpdate> getTimetables(QueryFilter filter) {

    if (filter != null) {
      final long filteringStart = System.currentTimeMillis();

      // A copy, not a view: a view filters the whole map again on every size() and iteration
      final List<EstimatedTimetableUpdate> timetableUpdates = timetableMap.values().stream().filter(filter::isMatch).toList();
      final long filteringDone = System.currentTimeMillis();

      if (filteringDone - filteringStart > 50) {
        LOG.info("Filtering timetables took {} ms", (filteringDone - filteringStart));
      }
      return timetableUpdates;
    }

    return timetableMap.values();
  }

}
