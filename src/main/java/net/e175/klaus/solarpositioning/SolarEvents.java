package net.e175.klaus.solarpositioning;

import static java.lang.Math.*;
import static net.e175.klaus.solarpositioning.JulianDate.toJulianDate;
import static net.e175.klaus.solarpositioning.MathUtil.*;

import java.time.*;
import java.util.*;
import java.util.function.DoubleFunction;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;

/**
 * Searches for solar events using a position provider. Use {@link #spa()} for SPA or {@link
 * #grena3()} for Grena3.
 *
 * <p>The {@code nextRise}, {@code nextSet} and {@code nextTransit} searches run forwards, excluding
 * {@code start} and including {@code end}. An empty result means the requested crossing does not
 * occur in that interval. Passing a returned instant as the next start searches for the following
 * event. An exact zero at the end counts if samples within the interval establish a crossing
 * direction. {@code forDate} collects all events in a local calendar date, including its start and
 * excluding the following date. Historical clock rollbacks that split a local date into separate
 * intervals are not supported. Rise and set are independent of transit.
 *
 * <p>Horizon crossings use the unrefracted, topocentric solar centre at sea level. The standard
 * sunrise horizon includes the conventional allowance for refraction and solar radius; twilight and
 * custom horizons use their specified geometric elevation. Terrain and weather are not modelled.
 * Search and date assignment use 100 ms resolution. Crossings closer together need not be
 * distinguished. Each search throws {@link ArithmeticException} if it reaches its evaluation limit.
 *
 * <p>Instants use Java's continuous, proleptic Gregorian time line, including before 1582. As in
 * the position API, UTC approximates UT1, and {@code deltaT} is TT minus UT1 in seconds. It is held
 * constant during each search. SPA supports years -2000 through 6000; Grena3 supports 2010 through
 * 2110. Both UT and TT must stay within the selected provider's range.
 */
public final class SolarEvents {
  // Orient both searches so the signed difference crosses zero from below.
  static final double RISING = 1.0;
  static final double SETTING = -1.0;

  private static final double HOURS_PER_SECOND = 1.0 / 3600.0;
  private static final long TIME_TOLERANCE_MILLIS = 100;
  private static final double TIME_TOLERANCE_HOURS =
      TIME_TOLERANCE_MILLIS * HOURS_PER_SECOND / 1000.0;

  // Roundoff margins in sine space. Hour angle needs more room because the sidereal
  // rotation accumulates many turns over the supported years.
  private static final double POSITION_ROUNDOFF = 1e-12;
  private static final double HOUR_ANGLE_ROUNDOFF = 1e-9;
  // A wider margin for classifying the start of a date only, not for locating crossings.
  private static final double HORIZON_STATE_TOLERANCE = 1e-8;

  private static final int MAX_SEARCH_EVALUATIONS = 65_536;
  // Fits a typical single-horizon day and bounds memory even for many horizons.
  private static final int MAX_CACHED_POSITIONS = 64;

  private static final SolarEvents SPA_INSTANCE =
      new SolarEvents(SPA::eventPosition, TimeRange.SPA);
  private static final SolarEvents GRENA3_INSTANCE =
      new SolarEvents(Grena3::eventPosition, TimeRange.GRENA3);

  private final PositionProvider provider;
  private final TimeRange range;

  /** Returns the shared, immutable event calculator using SPA positions. */
  public static SolarEvents spa() {
    return SPA_INSTANCE;
  }

  /** Returns the shared, immutable event calculator using Grena3, for years 2010 through 2110. */
  public static SolarEvents grena3() {
    return GRENA3_INSTANCE;
  }

  /**
   * Creates an event calculator with a custom solar-position model.
   *
   * @param provider position calculation; must satisfy {@link PositionProvider}'s contract
   * @param firstYear first supported year, inclusive, no earlier than -2000
   * @param lastYear last supported year, inclusive, no later than 6000
   * @return a calculator using the supplied provider
   */
  public static SolarEvents of(PositionProvider provider, int firstYear, int lastYear) {
    Objects.requireNonNull(provider);
    return new SolarEvents(provider, TimeRange.ofYears(firstYear, lastYear));
  }

  private SolarEvents(PositionProvider provider, TimeRange range) {
    this.provider = provider;
    this.range = range;
  }

  /**
   * Supplies unrefracted, sea-level solar positions. Julian dates are continuous UT, with TT
   * available via {@link JulianDate#julianEphemerisDay()}. Longitude is positive east.
   *
   * <p>This is a solar-model extension, not an arbitrary moving-object search. The sines of
   * elevation and hour angle must be continuous and have absolute second derivatives (in hours)
   * below {@code 0.1 * abs(cos(latitude)) + 0.0001} and {@code 0.1}, respectively. Hour angle is
   * independent of latitude and increases westwards through zero at upper transit. Results must be
   * deterministic; a provider must also be thread-safe if its calculator is shared between threads.
   */
  @FunctionalInterface
  public interface PositionProvider {
    Position position(JulianDate time, double latitude, double longitude);
  }

  /**
   * Coordinates needed by the search, in degrees.
   *
   * @param elevation unrefracted topocentric elevation of the solar centre
   * @param hourAngle geocentric local hour angle, positive west; any full-turn wrapping is accepted
   */
  public record Position(double elevation, double hourAngle) {
    public Position {
      if (!Double.isFinite(elevation) || !Double.isFinite(hourAngle)) {
        throw new IllegalArgumentException("non-finite solar position");
      }
    }
  }

  /** Conventional geometric elevations of the solar centre, in degrees. */
  public enum Horizon {
    SUNRISE_SUNSET(-50.0 / 60.0),
    CIVIL_TWILIGHT(-6.0),
    NAUTICAL_TWILIGHT(-12.0),
    ASTRONOMICAL_TWILIGHT(-18.0);

    private final double elevation;

    Horizon(double elevation) {
      this.elevation = elevation;
    }

    public double elevation() {
      return elevation;
    }
  }

  /** The solar centre's position relative to the selected horizon at the start of a date. */
  public enum HorizonState {
    ABOVE,
    BELOW,
    /** Within the numerical rounding allowance of the horizon. */
    ON_HORIZON
  }

  /**
   * All events in a local date, with inclusive start and exclusive end. Lists are immutable,
   * chronological, and use the requested time zone. A date may contain zero or multiple events of
   * each kind. A skipped calendar date has equal start and end and empty lists.
   *
   * @param start beginning of the local date
   * @param end beginning of the following local date
   * @param stateAtStart solar-centre state relative to the selected horizon at start
   * @param rises rising crossings
   * @param transits upper meridian transits, independent of the horizon
   * @param sets setting crossings
   */
  public record Day(
      ZonedDateTime start,
      ZonedDateTime end,
      HorizonState stateAtStart,
      List<ZonedDateTime> rises,
      List<ZonedDateTime> transits,
      List<ZonedDateTime> sets) {
    public Day {
      Objects.requireNonNull(start);
      Objects.requireNonNull(end);
      Objects.requireNonNull(stateAtStart);
      rises = List.copyOf(rises);
      transits = List.copyOf(transits);
      sets = List.copyOf(sets);
    }

    /** No horizon crossings and a start above the horizon; false for an empty date. */
    public boolean alwaysAbove() {
      return end.isAfter(start)
          && stateAtStart == HorizonState.ABOVE
          && rises.isEmpty()
          && sets.isEmpty();
    }

    /** No horizon crossings and a start below the horizon; false for an empty date. */
    public boolean alwaysBelow() {
      return end.isAfter(start)
          && stateAtStart == HorizonState.BELOW
          && rises.isEmpty()
          && sets.isEmpty();
    }
  }

  /**
   * Calculates standard sunrise, sunset and transit for a local date.
   *
   * @param date local calendar date
   * @param zone time zone defining the date and returned times
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds, held constant during the date
   * @return all events and initial horizon state
   */
  public Day forDate(
      LocalDate date, ZoneId zone, double latitude, double longitude, double deltaT) {
    return forDate(date, zone, latitude, longitude, deltaT, Horizon.SUNRISE_SUNSET);
  }

  /**
   * Calculates events for one standard horizon and a local date.
   *
   * @param date local calendar date
   * @param zone time zone defining the date and returned times
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param horizon selected sunrise or twilight horizon
   * @return all events and initial horizon state
   */
  public Day forDate(
      LocalDate date,
      ZoneId zone,
      double latitude,
      double longitude,
      double deltaT,
      Horizon horizon) {
    return forDate(date, zone, latitude, longitude, deltaT, horizon.elevation());
  }

  /**
   * Calculates events for one custom geometric elevation and a local date.
   *
   * @param date local calendar date
   * @param zone time zone defining the date and returned times
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param elevationAngle solar-centre elevation in degrees, from -90 to 90
   * @return all events and initial horizon state
   */
  public Day forDate(
      LocalDate date,
      ZoneId zone,
      double latitude,
      double longitude,
      double deltaT,
      double elevationAngle) {
    return forDateMultiple(date, zone, latitude, longitude, deltaT, elevationAngle)
        .get(elevationAngle);
  }

  /**
   * Calculates a local date for several standard horizons, sharing the transit search.
   *
   * @param date local calendar date
   * @param zone time zone defining the date and returned times
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param horizons selected sunrise or twilight horizons; duplicates are ignored
   * @return an immutable map, one result per distinct horizon
   */
  public Map<Horizon, Day> forDateMultiple(
      LocalDate date,
      ZoneId zone,
      double latitude,
      double longitude,
      double deltaT,
      Horizon... horizons) {
    var days =
        forDateMultiple(
            date,
            zone,
            latitude,
            longitude,
            deltaT,
            Arrays.stream(horizons).mapToDouble(Horizon::elevation).toArray());
    Map<Horizon, Day> result = new EnumMap<>(Horizon.class);
    for (Horizon horizon : horizons) result.put(horizon, days.get(horizon.elevation()));
    return Map.copyOf(result);
  }

  /**
   * Calculates a local date for several custom elevations, sharing the transit search.
   *
   * @param date local calendar date
   * @param zone time zone defining the date and returned times
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param elevationAngles geometric solar-centre elevations, from -90 to 90; duplicates are
   *     ignored
   * @return an immutable map, one result per distinct elevation
   */
  public Map<Double, Day> forDateMultiple(
      LocalDate date,
      ZoneId zone,
      double latitude,
      double longitude,
      double deltaT,
      double... elevationAngles) {
    checkLatLonRange(latitude, longitude);
    for (double elevation : elevationAngles) checkElevationAngle(elevation);
    ZonedDateTime start = date.atStartOfDay(zone), end = date.plusDays(1).atStartOfDay(zone);
    Instant startTime = start.toInstant(), endTime = end.toInstant();
    checkInterval(range, startTime, endTime, deltaT);
    // Hour angle is independent of latitude, so transit can use the same positions.
    var positions = cachedPositions(latitude, longitude, deltaT);
    var transits = collect(start, end, deltaT, t -> findTransit(t, endTime, positions));
    double initialSinElevation = sinElevation(positions.apply(toJulianDate(startTime)));

    Map<Double, Day> result = new HashMap<>();
    for (double elevation : elevationAngles) {
      if (result.containsKey(elevation)) continue;

      double sinHorizon = sin(toRadians(elevation));
      var state = horizonState(initialSinElevation - sinHorizon);
      DoubleUnaryOperator sineDifference = jd -> sinElevation(positions.apply(jd)) - sinHorizon;
      var rises =
          collect(
              start,
              end,
              deltaT,
              t -> findElevationCrossing(t, endTime, latitude, RISING, sineDifference));
      var sets =
          collect(
              start,
              end,
              deltaT,
              t -> findElevationCrossing(t, endTime, latitude, SETTING, sineDifference));
      result.put(elevation, new Day(start, end, state, rises, transits, sets));
    }
    return Map.copyOf(result);
  }

  private static HorizonState horizonState(double sineDifference) {
    if (abs(sineDifference) <= HORIZON_STATE_TOLERANCE) return HorizonState.ON_HORIZON;
    return sineDifference > 0 ? HorizonState.ABOVE : HorizonState.BELOW;
  }

  // Keep the first samples (including the shared endpoints) for this date query only.
  private DoubleFunction<Position> cachedPositions(
      double latitude, double longitude, double deltaT) {
    Map<JulianDate, Position> samples = new HashMap<>();
    return jd -> {
      var time = new JulianDate(jd, deltaT);
      var position = samples.get(time);
      if (position == null) {
        position = provider.position(time, latitude, longitude);
        if (samples.size() < MAX_CACHED_POSITIONS) samples.put(time, position);
      }
      return position;
    };
  }

  private List<ZonedDateTime> collect(
      ZonedDateTime start,
      ZonedDateTime end,
      double deltaT,
      Function<Instant, Optional<Instant>> next) {
    // Include a boundary crossing to the search's resolution, within the provider's UT/TT range.
    Instant startTime = start.toInstant();
    Instant cursor = startTime.minusMillis(TIME_TOLERANCE_MILLIS);
    if (range.beforeStart(cursor, deltaT)) cursor = startTime;
    double startDay = toJulianDate(startTime), endDay = toJulianDate(end.toInstant());
    List<ZonedDateTime> result = new ArrayList<>();
    while (true) {
      var event = next.apply(cursor);
      if (event.isEmpty()) break;
      Instant time = event.orElseThrow();
      assert time.isAfter(cursor);
      cursor = time;
      // A timestamp that rounds to the boundary belongs to the following date.
      double day = toJulianDate(cursor);
      if (day >= endDay) break;
      if (day >= startDay) {
        if (cursor.isBefore(startTime)) cursor = startTime;
        result.add(cursor.atZone(start.getZone()));
      }
    }
    return List.copyOf(result);
  }

  /**
   * Finds the first rising crossing of a standard horizon.
   *
   * @param start exclusive start instant
   * @param end inclusive end instant
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param horizon selected sunrise or twilight horizon
   * @return the crossing time, or empty when absent
   */
  public Optional<Instant> nextRise(
      Instant start,
      Instant end,
      double latitude,
      double longitude,
      double deltaT,
      Horizon horizon) {
    return nextRise(start, end, latitude, longitude, deltaT, horizon.elevation());
  }

  /**
   * Finds the first setting crossing of a standard horizon.
   *
   * @param start exclusive start instant
   * @param end inclusive end instant
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param horizon selected sunrise or twilight horizon
   * @return the crossing time, or empty when absent
   */
  public Optional<Instant> nextSet(
      Instant start,
      Instant end,
      double latitude,
      double longitude,
      double deltaT,
      Horizon horizon) {
    return nextSet(start, end, latitude, longitude, deltaT, horizon.elevation());
  }

  /**
   * Finds the first rising crossing of a custom geometric elevation, without adding refraction.
   *
   * @param start exclusive start instant
   * @param end inclusive end instant
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param elevationAngle solar-centre elevation in degrees, from -90 to 90
   * @return the crossing time, or empty when absent; a tangency alone is not a crossing
   */
  public Optional<Instant> nextRise(
      Instant start,
      Instant end,
      double latitude,
      double longitude,
      double deltaT,
      double elevationAngle) {
    return nextCrossing(start, end, latitude, longitude, deltaT, elevationAngle, RISING);
  }

  /**
   * Finds the first setting crossing of a custom geometric elevation, without adding refraction.
   *
   * @param start exclusive start instant
   * @param end inclusive end instant
   * @param latitude observer latitude in degrees, positive north
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @param elevationAngle solar-centre elevation in degrees, from -90 to 90
   * @return the crossing time, or empty when absent; a tangency alone is not a crossing
   */
  public Optional<Instant> nextSet(
      Instant start,
      Instant end,
      double latitude,
      double longitude,
      double deltaT,
      double elevationAngle) {
    return nextCrossing(start, end, latitude, longitude, deltaT, elevationAngle, SETTING);
  }

  /**
   * Finds the first upper meridian transit (solar noon). This is not necessarily the instant of
   * maximum elevation. Transit is independent of the observer's latitude and selected horizon.
   *
   * @param start exclusive start instant
   * @param end inclusive end instant
   * @param longitude observer longitude in degrees, positive east
   * @param deltaT TT minus UT1 in seconds
   * @return the transit time, or empty when absent
   */
  public Optional<Instant> nextTransit(
      Instant start, Instant end, double longitude, double deltaT) {
    checkLatLonRange(0.0, longitude);
    checkInterval(range, start, end, deltaT);
    return findTransit(
        start, end, jd -> provider.position(new JulianDate(jd, deltaT), 0.0, longitude));
  }

  private static Optional<Instant> findTransit(
      Instant start, Instant end, DoubleFunction<Position> positions) {
    return search(
        start,
        end,
        0.1,
        HOUR_ANGLE_ROUNDOFF,
        jd -> sin(toRadians(positions.apply(jd).hourAngle())));
  }

  private Optional<Instant> nextCrossing(
      Instant start,
      Instant end,
      double latitude,
      double longitude,
      double deltaT,
      double elevationAngle,
      double direction) {
    checkLatLonRange(latitude, longitude);
    checkElevationAngle(elevationAngle);
    checkInterval(range, start, end, deltaT);
    double sinHorizon = sin(toRadians(elevationAngle));
    return findElevationCrossing(
        start,
        end,
        latitude,
        direction,
        jd ->
            sinElevation(provider.position(new JulianDate(jd, deltaT), latitude, longitude))
                - sinHorizon);
  }

  // Searches a validated interval using a signed difference in sine of elevation.
  static Optional<Instant> findElevationCrossing(
      Instant start,
      Instant end,
      double latitude,
      double direction,
      DoubleUnaryOperator sineDifference) {
    // Engineering estimate for |f''| in hours: daily rotation contributes about
    // (2*pi/24)^2 * cos(latitude) = 0.069 * cos(latitude). Round up to 0.1 and
    // retain a floor for slower solar motion and parallax, including at the poles.
    double cosLatitude = abs(cos(toRadians(latitude)));
    double curvature = 0.1 * cosLatitude + 0.0001;
    // The hour-angle term in sine of elevation is multiplied by cos(latitude).
    double roundoff = POSITION_ROUNDOFF + HOUR_ANGLE_ROUNDOFF * cosLatitude;
    return search(
        start, end, curvature, roundoff, jd -> direction * sineDifference.applyAsDouble(jd));
  }

  // Zenith angles are in degrees. Apparent zenith is only supplied at refracted endpoints.
  static double crossingValueFromZenith(
      double geometricZenith, double apparentZenith, double targetAngle, double sineThreshold) {
    // Use the same zenith-to-elevation conversion as SolarPosition.elevation().
    if (apparentZenith >= 0.0
        && apparentZenith <= 180.0
        && (90.0 - apparentZenith) - targetAngle == 0.0) {
      return 0.0;
    }
    return sin(toRadians(90.0 - geometricZenith)) - sineThreshold;
  }

  private static double sinElevation(Position position) {
    return sin(toRadians(position.elevation()));
  }

  private static Optional<Instant> search(
      Instant start, Instant end, double curvature, double roundoff, DoubleUnaryOperator position) {
    Duration duration = Duration.between(start, end);
    double hours = (duration.getSeconds() + duration.getNano() / 1e9) * HOURS_PER_SECOND;
    if (hours == 0.0) {
      return Optional.empty();
    }
    // Evaluate the exact Instant we return, so rounding cannot rediscover the same crossing
    // when the caller uses it as the next search's start.
    DoubleUnaryOperator julianDay = t -> toJulianDate(at(start, end, t, hours));
    var search = new CrossingSearch(julianDay, position, curvature, roundoff);
    double b = search.value(hours);
    double crossing = search.find(0.0, hours, search.value(0.0), b);
    if (Double.isNaN(crossing) && b == 0.0) {
      double before = max(0.0, hours - TIME_TOLERANCE_HOURS);
      // The endpoint slope can differ from the chord slope by at most M*w/2.
      // Use the actual Julian dates to account for timestamp rounding.
      double widthHours = search.sampleWidthHours(before, hours);
      if (-search.value(before) > curvature * widthHours * widthHours / 2.0 + 2.0 * ulp(1.0)) {
        crossing = hours;
      }
    }
    if (Double.isNaN(crossing)) {
      return Optional.empty();
    }
    Instant event = at(start, end, crossing, hours);
    assert event.isAfter(start) && !event.isAfter(end);
    return Optional.of(event);
  }

  static void checkInterval(TimeRange range, Instant start, Instant end, double deltaT) {
    if (!Double.isFinite(deltaT) || end.isBefore(start)) {
      throw new IllegalArgumentException("invalid search interval or deltaT");
    }
    if (!range.contains(start, deltaT) || !range.contains(end, deltaT)) {
      throw new IllegalArgumentException("search interval outside provider's supported years");
    }
  }

  private static Instant at(Instant start, Instant end, double hours, double durationHours) {
    // Preserve the inclusive endpoint exactly; a double round-trip can move it into the prior date.
    if (hours == durationHours) return end;
    double seconds = hours * 3600.0;
    long wholeSeconds = (long) seconds;
    Instant time =
        start.plusSeconds(wholeSeconds).plusNanos((long) ((seconds - wholeSeconds) * 1e9));
    return time.isAfter(end) ? end : time;
  }

  // Search times are offsets in hours from the start of the interval.
  private static final class CrossingSearch {
    private final DoubleUnaryOperator julianDay;
    private final DoubleUnaryOperator position;
    private final double curvature;
    private final double roundoff;
    private int remaining = MAX_SEARCH_EVALUATIONS;

    CrossingSearch(
        DoubleUnaryOperator julianDay,
        DoubleUnaryOperator position,
        double curvature,
        double roundoff) {
      this.julianDay = julianDay;
      this.position = position;
      this.curvature = curvature;
      this.roundoff = roundoff;
    }

    double sampleWidthHours(double start, double end) {
      return (julianDay.applyAsDouble(end) - julianDay.applyAsDouble(start)) * 24.0;
    }

    double value(double time) {
      if (remaining == 0) {
        throw new ArithmeticException("solar event search exceeded its evaluation limit");
      }
      remaining--;
      return position.applyAsDouble(julianDay.applyAsDouble(time));
    }

    double find(double start, double end, double a, double b) {
      // Standard interpolation bounds: slope error M*w/2, chord error M*w*w/8.
      // https://dlmf.nist.gov/3.3.E5. Use the actual Julian-date sample spacing,
      // so the margin accounts for position roundoff alone.
      double widthHours = sampleWidthHours(start, end);
      double curvatureWidthSquared = curvature * widthHours * widthHours;
      double slopeMargin = curvatureWidthSquared / 2.0 + 2.0 * roundoff;
      double change = b - a;
      if (change <= -slopeMargin
          || ((a > 0.0) == (b > 0.0)
              && min(abs(a), abs(b)) > curvatureWidthSquared / 8.0 + roundoff)) {
        return Double.NaN;
      }
      if (change > slopeMargin) {
        // A strictly increasing interval can cross zero only if its endpoints bracket it.
        return a < 0.0 && b >= 0.0 ? refine(start, end, a, b) : Double.NaN;
      }
      double durationHours = end - start;
      if (durationHours <= TIME_TOLERANCE_HOURS) {
        return a < 0.0 && b > 0.0 ? end : Double.NaN;
      }
      double middle = start + durationHours / 2.0;
      double m = value(middle);
      // Keep a shallow crossing inside a bracket instead of splitting at zero.
      // Each child spans at most w/2 + min(100 ms, w/4). Even an 8001-year interval
      // reaches 100 ms in fewer than 50 splits along any path.
      if (m == 0.0 && (a != 0.0 || b != 0.0)) {
        middle += min(TIME_TOLERANCE_HOURS, durationHours / 4.0);
        m = value(middle);
      }
      assert start < middle && middle < end;
      double left = find(start, middle, a, m);
      return Double.isNaN(left) ? find(middle, end, m, b) : left;
    }

    double refine(double start, double end, double a, double b) {
      assert start < end;
      assert a < 0.0 && b >= 0.0;
      // ITP (Oliveira & Takahashi): https://doi.org/10.1145/3423597.
      // Use k1 = 0.2 / initial width, k2 = 2, n0 = 1. The projection allows
      // at most one extra iteration over bisection while favouring interpolation.
      double scale = 0.2 / (end - start);
      // Maximum remaining width after a step; halve the allowance each time.
      double maxWidth = TIME_TOLERANCE_HOURS;
      while (maxWidth < end - start) {
        maxWidth *= 2.0;
      }
      while (end - start > TIME_TOLERANCE_HOURS) {
        double width = end - start;
        double middle = start + width / 2.0;
        // Equal values can occur on a rounded zero; use the midpoint then.
        double interpolated = a == b ? middle : start - a * width / (b - a);
        double towardsMiddle = middle - interpolated;
        double truncated =
            interpolated + copySign(min(scale * width * width, abs(towardsMiddle)), towardsMiddle);
        double radius = max(0.0, maxWidth - width / 2.0);
        double trial = middle + max(-radius, min(radius, truncated - middle));
        double value = value(trial);
        if (value > 0.0) {
          end = trial;
          b = value;
        } else {
          start = trial;
          a = value;
        }
        assert a <= 0.0 && b >= 0.0;
        maxWidth /= 2.0;
      }
      // Keep the later endpoint, so the next search cannot rediscover this crossing.
      return end;
    }
  }
}
