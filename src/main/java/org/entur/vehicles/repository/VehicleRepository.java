package org.entur.vehicles.repository;

import org.entur.avro.realtime.siri.model.MonitoredVehicleJourneyRecord;
import org.entur.avro.realtime.siri.model.VehicleActivityRecord;
import org.entur.vehicles.data.OccupancyEnumeration;
import org.entur.vehicles.data.OccupancyStatus;
import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.data.VehicleModeEnumeration;
import org.entur.vehicles.data.VehicleStatusEnumeration;
import org.entur.vehicles.data.VehicleUpdate;
import org.entur.vehicles.data.model.Codespace;
import org.entur.vehicles.data.model.DatedServiceJourney;
import org.entur.vehicles.data.model.Line;
import org.entur.vehicles.data.model.Location;
import org.entur.vehicles.data.model.MonitoredCall;
import org.entur.vehicles.data.model.Operator;
import org.entur.vehicles.data.model.ProgressBetweenStops;
import org.entur.vehicles.data.model.ServiceJourney;
import org.entur.vehicles.graphql.publishers.VehicleUpdateRxPublisher;
import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.entur.vehicles.repository.helpers.Bearing;
import org.entur.vehicles.repository.helpers.Util;
import org.entur.vehicles.service.InvalidLocationRegistry;
import org.entur.vehicles.service.LineService;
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
public class VehicleRepository {

  private static final Logger LOG = LoggerFactory.getLogger(VehicleRepository.class);

  private static final double MIN_BEARING_CALCULATION_DISTANCE_METERS = 20;
  private static final Duration MAX_BEARING_CALCULATION_GAP = Duration.ofMinutes(3);
  private final PrometheusMetricsService metricsService;

  private final AutoPurgingVehicleMap vehicles;

  private final LineService lineService;

  private final ServiceJourneyService serviceJourneyService;

  private VehicleUpdateRxPublisher publisher;

  private final long maxValidityInMinutes;

  private final boolean bearingCalculationEnabled;

  private final InvalidLocationRegistry invalidLocations;

  public VehicleRepository(
          @Autowired PrometheusMetricsService metricsService,
          @Autowired LineService lineService,
          @Autowired ServiceJourneyService serviceJourneyService,
          @Autowired AutoPurgingVehicleMap vehicles,
          @Value("${vehicle.updates.max.validity.minutes}") long maxValidityInMinutes,
          @Value("${vehicle.bearing.calculation.enabled:true}") boolean bearingCalculationEnabled,
          @Autowired VehicleUpdateRxPublisher publisher,
          @Autowired InvalidLocationRegistry invalidLocations) {
    this.metricsService = metricsService;
    this.lineService = lineService;
    this.serviceJourneyService = serviceJourneyService;
    this.vehicles = vehicles;
    this.maxValidityInMinutes = maxValidityInMinutes;
    this.bearingCalculationEnabled = bearingCalculationEnabled;
    this.publisher = publisher;
    this.publisher.setRepository(this);
    this.invalidLocations = invalidLocations;
  }

  public void addAll(List<VehicleActivityRecord> vehicleList) {
    for (VehicleActivityRecord vehicleActivity : vehicleList) {
      add(vehicleActivity);
    }
  }

  /**
   * @return the stored vehicle, or null when the update was dropped
   */
  public VehicleUpdate add(VehicleActivityRecord vehicleActivity) {
    try {
      MonitoredVehicleJourneyRecord journey = vehicleActivity.getMonitoredVehicleJourney();

      if (journey.getVehicleLocation() == null
              || journey.getVehicleLocation().getLatitude() == null
              || journey.getVehicleLocation().getLongitude() == null) {
        // No usable location - ignoring
        metricsService.markDropped(PrometheusMetricsService.TYPE_VEHICLE, "no_location", 1);
        return null;
      }

      final Codespace codespace = Codespace.getCodespace(journey.getDataSource().toString());

      String vehicleRef = null;
      if (journey.getVehicleRef() != null) {
        vehicleRef = journey.getVehicleRef().toString();
      }
      String lineRef = null;
      if (journey.getLineRef() != null) {
        lineRef = journey.getLineRef().toString();
      }

      String serviceJourneyId = null;
      String datedServiceJourneyId = null;
      String date = null;
      if (journey.getFramedVehicleJourneyRef() != null &&
              journey.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef() != null) {
        serviceJourneyId = journey.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef().toString();
        date = journey.getFramedVehicleJourneyRef().getDataFrameRef().toString();
      }
      if (journey.getVehicleJourneyRef() != null) {
        datedServiceJourneyId = journey.getVehicleJourneyRef().toString();
      }

      final StorageKey key = new StorageKey(codespace, vehicleRef, lineRef, serviceJourneyId, datedServiceJourneyId);

      final VehicleUpdate v = vehicles.getOrDefault(key, new VehicleUpdate());

      v.setCodespace(codespace);

      v.setVehicleId(vehicleRef);

      final Location previousLocation = v.getLocation();
      final ZonedDateTime previousRecordedAt = v.getLastUpdated();

      final Location location = new Location(
              journey.getVehicleLocation().getLongitude(),
              journey.getVehicleLocation().getLatitude()
      );
      // Decided once per position: the filter reads the flag instead of each vehicle's location
      final boolean locationInvalid = invalidLocations.isInvalid(location);
      // Updates of one vehicle can run on several Pub/Sub threads at once and all mutate this
      // VehicleUpdate; setting the pair under one lock keeps the stored flag with its location
      synchronized (v) {
        v.setLocation(location);
        v.setLocationInvalid(locationInvalid);
      }

      if (vehicleActivity.getProgressBetweenStops() != null) {
        if (vehicleActivity.getProgressBetweenStops().getLinkDistance() != null &&
                vehicleActivity.getProgressBetweenStops().getPercentage() != null
        ) {
          ProgressBetweenStops progressBetweenStops = new ProgressBetweenStops(
                  vehicleActivity.getProgressBetweenStops().getLinkDistance(),
                  vehicleActivity.getProgressBetweenStops().getPercentage()
          );
          v.setProgressBetweenStops(progressBetweenStops);
        }
      }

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

      if (journey.getLocationRecordedAtTime() != null) {
        v.setLastUpdated(convert(journey.getLocationRecordedAtTime()));
      } else if (vehicleActivity.getRecordedAtTime() != null) {
        v.setLastUpdated(convert(vehicleActivity.getRecordedAtTime()));
      } else {
        v.setLastUpdated(ZonedDateTime.now());
      }

      v.setMonitored(journey.getMonitored() != null ? journey.getMonitored():true);


      if (journey.getBearing() != null) {
        v.setBearing(journey.getBearing().doubleValue());
        v.setBearingCalculated(false);
      } else if (bearingCalculationEnabled && previousLocation != null) {
        calculateBearing(v, previousLocation, previousRecordedAt);
      }
      if (journey.getVelocity() != null) {
        v.setSpeed(journey.getVelocity().doubleValue());
      }

      CharSequence operatorRef = journey.getOperatorRef();

      VehicleModeEnumeration mode = containsValues(journey.getVehicleModes())
              ? VehicleModeEnumeration.fromValue(journey.getVehicleModes().get(0).toString())
              : null;
      if (mode == null) {
        // getServiceJourney() is the dated journey's when there is one.
        String planned = v.getServiceJourney() != null ? v.getServiceJourney().getId() : null;
        mode = lineService.getTransportMode(planned, lineRef);
      }
      if (mode == null && operatorRef != null) {
        mode = Util.resolveModeByOperator(operatorRef.toString());
      }
      v.setMode(mode != null ? mode : VehicleModeEnumeration.BUS);

      if (operatorRef != null) {
        v.setOperator(OperatorService.getOperator(operatorRef.toString()));
      }else {
        v.setOperator(Operator.DEFAULT);
      }

      if (journey.getDirectionRef() != null) {
        v.setDirection( journey.getDirectionRef().toString());
      }

      if (containsValues(journey.getOriginNames())) {
        v.setOriginName(journey.getOriginNames().get(0).getValue().toString());
      }

      if (journey.getOriginRef() != null) {
        v.setOriginRef(journey.getOriginRef().toString());
      }

      if (containsValues(journey.getDestinationNames())) {
        v.setDestinationName(journey.getDestinationNames().get(0).getValue().toString());
      } else if (v.getServiceJourney() != null) {
        // Optional in SIRI VM; fall back to what NeTEx plans for the monitored stop.
        Integer stopOrder = journey.getMonitoredCall() != null ? journey.getMonitoredCall().getOrder() : null;
        String destination = serviceJourneyService.getDestinationDisplay(v.getServiceJourney().getId(), stopOrder);
        if (destination != null) {
          v.setDestinationName(destination);
        }
      }

      if (journey.getDestinationRef() != null) {
        v.setDestinationRef(journey.getDestinationRef().toString());
      }

      if (journey.getOccupancy() != null) {
        v.setOccupancy(OccupancyEnumeration.fromValue(journey.getOccupancy().toString()));
        v.setOccupancyStatus(OccupancyStatus.fromValue(journey.getOccupancy().toString()));
      } else {
        v.setOccupancy(OccupancyEnumeration.UNKNOWN);
        v.setOccupancyStatus(OccupancyStatus.noData);
      }

      if (journey.getInCongestion() != null) {
        v.setInCongestion(journey.getInCongestion());
      }

      if (journey.getDelay() != null) {
        v.setDelay(Duration.parse(journey.getDelay()).getSeconds());
      }

      if (journey.getMonitoredCall() != null) {
        MonitoredCall monitoredCall = new MonitoredCall();
        if (journey.getMonitoredCall().getStopPointRef() != null) {
          monitoredCall.setStopPointRef(journey.getMonitoredCall().getStopPointRef().toString());
        }
        if (journey.getMonitoredCall().getOrder() != null) {
          monitoredCall.setOrder(journey.getMonitoredCall().getOrder());
        }
        if (journey.getMonitoredCall().getVehicleAtStop() != null) {
          monitoredCall.setVehicleAtStop(journey.getMonitoredCall().getVehicleAtStop());
        }
        v.setMonitoredCall(monitoredCall);
      }

      if (vehicleActivity.getValidUntilTime() != null) {
        final ZonedDateTime expiration = convert(vehicleActivity.getValidUntilTime());

        if (expiration.isAfter(ZonedDateTime.now().plusMinutes(maxValidityInMinutes))) {
          v.setExpiration(ZonedDateTime.now().plusMinutes(maxValidityInMinutes));
        } else {
          v.setExpiration(expiration);
        }
      } else {
        v.setExpiration(ZonedDateTime.now().plusMinutes(10));
      }

      if (journey.getVehicleStatus() != null) {
        v.setVehicleStatus(VehicleStatusEnumeration.fromValue(journey.getVehicleStatus().toString()));
      }

      vehicles.put(key, v);
      publisher.publishUpdate(v);

      metricsService.markVehicleUpdate(1, v.getCodespace());
      return v;
    }
    catch (RuntimeException e) {
      LOG.warn("Update ignored.", e);
      metricsService.markDropped(PrometheusMetricsService.TYPE_VEHICLE, "mapping_error", 1);
      return null;
    }
  }

  /**
   * Derives a bearing from the previous position to the current one, for producers that report none.
   * Keeps the previous bearing when the vehicle has barely moved (GPS jitter at a stop would point
   * anywhere) or the update is not newer than the stored one. When the positions are so far apart in
   * time that the straight line between them says little about the current heading, a bearing this
   * service calculated earlier is cleared; one the producer reported is kept, as it always has been.
   */
  private static void calculateBearing(VehicleUpdate v, Location previous, ZonedDateTime previousRecordedAt) {
    if (previousRecordedAt == null || !v.getLastUpdated().isAfter(previousRecordedAt)) {
      return;
    }
    final Location current = v.getLocation();
    if (Bearing.distanceMeters(previous.getLatitude(), previous.getLongitude(),
            current.getLatitude(), current.getLongitude()) < MIN_BEARING_CALCULATION_DISTANCE_METERS) {
      return;
    }
    if (Duration.between(previousRecordedAt, v.getLastUpdated()).compareTo(MAX_BEARING_CALCULATION_GAP) > 0) {
      if (v.isBearingCalculated()) {
        v.setBearing(null);
        v.setBearingCalculated(false);
      }
      return;
    }
    v.setBearing(Bearing.initialBearing(previous.getLatitude(), previous.getLongitude(),
            current.getLatitude(), current.getLongitude()));
    v.setBearingCalculated(true);
  }

  public Collection<VehicleUpdate> getVehicles(QueryFilter filter) {

    if (filter != null) {
      final long filteringStart = System.currentTimeMillis();

      // A copy, not a view: a view filters the whole map again on every size() and iteration
      final List<VehicleUpdate> vehicleUpdates = vehicles.values().stream().filter(filter::isMatch).toList();
      final long filteringDone = System.currentTimeMillis();

      if (filteringDone - filteringStart > 50) {
        LOG.info("Filtering vehicles took {} ms", (filteringDone - filteringStart));
      }
      return vehicleUpdates;
    }

    return vehicles.values();
  }
}
