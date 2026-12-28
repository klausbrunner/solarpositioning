package net.e175.klaus.solarpositioning;

import static java.lang.Math.*;

/**
 * Calculate topocentric solar position using the ENEA/Grena algorithm.
 *
 * <p>This follows the no. 3 algorithm described in Grena, 'Five new algorithms for the computation
 * of sun position from 2010 to 2110', Solar Energy 86 (2012) pp. 1323-1337.
 *
 * <p>This is <i>not</i> a port of the C code, but a re-implementation based on the published
 * procedure.
 *
 * @author Klaus Brunner
 */
final class Grena3 {

  static final double REFRACTION_CUTOFF = 0.0;

  private Grena3() {}

  record TimeDependent(double siderealTime, double alpha, double sinDelta, double cosDelta) {}

  static SolarPosition calculateSolarPositionWithTimeDependentParts(
      double latitude, double longitude, double pressure, double temperature, TimeDependent parts) {
    MathUtil.checkLatLonRange(latitude, longitude);
    var position = position(parts, latitude, longitude);
    return new SolarPosition(
        MathUtil.limitTo(toDegrees(position.azimuthRadians() + PI), 360.0),
        zenithAngle(position.elevationRadians(), pressure, temperature));
  }

  private static double zenithAngle(double elevation, double pressure, double temperature) {
    double zenith = PI / 2 - elevation;
    if (MathUtil.checkRefractionParamsUsable(pressure, temperature)
        && elevation > REFRACTION_CUTOFF) {
      zenith -= refractionCorrection(elevation, pressure, temperature);
    }
    return toDegrees(zenith);
  }

  private static double refractionPhase(double elevation) {
    return elevation + 0.003138 / (elevation + 0.08919);
  }

  // Radians on the active branch; callers apply REFRACTION_CUTOFF.
  static double refractionCorrection(double elevation, double pressure, double temperature) {
    return (0.08422 * (pressure / 1000))
        / ((273.0 + temperature) * tan(refractionPhase(elevation)));
  }

  static double refractionSlopeBound(Atmosphere atmosphere) {
    // The phase derivative is at most one, and sin(phase) is smallest at the cutoff.
    double phase = refractionPhase(REFRACTION_CUTOFF);
    return refractionCorrection(REFRACTION_CUTOFF, atmosphere.pressure(), atmosphere.temperature())
        / (sin(phase) * cos(phase));
  }

  static SolarEvents.Position eventPosition(JulianDate time, double latitude, double longitude) {
    var parts = calculateTimeDependentParts(time);
    var position = position(parts, latitude, longitude);
    // Match the zenith-to-elevation conversion of the public position.
    double zenith = toDegrees(PI / 2 - position.elevationRadians());
    return new SolarEvents.Position(90.0 - zenith, toDegrees(position.hourAngleRadians()));
  }

  static double elevationCrossingValue(
      JulianDate time,
      double latitude,
      double longitude,
      ElevationTarget target,
      double sineThreshold,
      Atmosphere endpointAtmosphere) {
    double elevation =
        position(calculateTimeDependentParts(time), latitude, longitude).elevationRadians();
    double apparentZenith =
        endpointAtmosphere == null
            ? Double.NaN
            : zenithAngle(
                elevation, endpointAtmosphere.pressure(), endpointAtmosphere.temperature());
    return SolarEvents.crossingValueFromZenith(
        toDegrees(PI / 2 - elevation), apparentZenith, target.angle(), sineThreshold);
  }

  // Unrefracted angles in radians; azimuth is measured westwards from south.
  private record Position(
      double elevationRadians, double azimuthRadians, double hourAngleRadians) {}

  static TimeDependent calculateTimeDependentParts(JulianDate time) {
    // Continuous days from Grena's epoch (2060-01-01), avoiding the rounded calendar formula.
    final double t = time.julianDate() - 2473459.5;
    final double tE = t + 1.1574e-5 * time.deltaT();
    final double omegaAtE = 0.0172019715 * tE;

    final double lambda =
        -1.388803
            + 1.720279216e-2 * tE
            + 3.3366e-2 * sin(omegaAtE - 0.06172)
            + 3.53e-4 * sin(2.0 * omegaAtE - 0.1163);

    final double epsilon = 4.089567e-1 - 6.19e-9 * tE;

    final double sLambda = sin(lambda);
    final double cLambda = cos(lambda);
    final double sEpsilon = sin(epsilon);
    final double cEpsilon = sqrt(1 - sEpsilon * sEpsilon);

    double alpha = atan2(sLambda * cEpsilon, cLambda);
    if (alpha < 0) {
      alpha += 2 * PI;
    }

    final double sDelta = sLambda * sEpsilon;
    final double cDelta = sqrt(1 - sDelta * sDelta);
    return new TimeDependent(1.7528311 + 6.300388099 * t, alpha, sDelta, cDelta);
  }

  private static Position position(TimeDependent parts, double latitude, double longitude) {
    // Wrap H to [-π, π) by subtracting whole turns with a single rounding.
    final double angle = parts.siderealTime() + toRadians(longitude) - parts.alpha() + PI;
    final double H = MathUtil.multiplyAdd(-floor(angle / (2 * PI)), 2 * PI, angle) - PI;

    // end of "short procedure"
    final double sPhi = sin(toRadians(latitude));
    final double cPhi = sqrt(1 - sPhi * sPhi);
    final double sDelta = parts.sinDelta();
    final double cDelta = parts.cosDelta();
    final double sH = sin(H);
    final double cH = cos(H);

    // Roundoff can put the sine just outside [-1, 1] at the zenith or nadir.
    final double sEpsilon0 = max(-1.0, min(1.0, sPhi * sDelta + cPhi * cDelta * cH));
    final double eP = asin(sEpsilon0) - 4.26e-5 * sqrt(1.0 - sEpsilon0 * sEpsilon0);
    final double gamma = atan2(sH, cH * sPhi - (sDelta * cPhi) / cDelta);

    return new Position(eP, gamma, H);
  }
}
