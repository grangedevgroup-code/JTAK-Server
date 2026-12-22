package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Scanner;

/** The angle between true and magnetic north, from the World Magnetic Model that NOAA publishes. */
public final class MagneticField {
    private static final String COEFFICIENT_FILE = "wmm2025.cof";
    private static final int MAX_DEGREE = 12;
    private static final double REFERENCE_RADIUS_KM = 6371.2;
    private static final double METERS_PER_KM = 1000;
    private static final double SEMI_MAJOR_KM = Geo.SEMI_MAJOR_METERS / METERS_PER_KM;
    // Heights beyond this are CoT's marker for an unknown height rather than a real one.
    private static final double MAX_HEIGHT_KM = 1000;
    private static final double MIN_SIN_COLATITUDE = 1e-12;

    private static final MagneticField MODEL = load();

    private double epoch;
    // Gauss coefficients in nanotesla and their yearly change, indexed by degree and order.
    private final double[][] g = triangle();
    private final double[][] h = triangle();
    private final double[][] gChange = triangle();
    private final double[][] hChange = triangle();

    /** A point's distance from the Earth's center and its geocentric latitude in radians. */
    private record Geocentric(double radiusKm, double lat) {
    }

    private MagneticField() {
    }

    /** The degrees from true north to magnetic north, positive when magnetic north lies east. */
    public static double declination(Geo.Position p, double heightMeters, Instant when) {
        return MODEL.declinationAt(p, heightMeters, decimalYear(when));
    }

    /** The magnetic bearing at a place and time for a true bearing. */
    public static double magneticBearing(double trueBearing, Geo.Position p, double heightMeters, Instant when) {
        return Geo.normalizeBearing(trueBearing - declination(p, heightMeters, when));
    }

    static double declinationForYear(Geo.Position p, double heightMeters, double year) {
        return MODEL.declinationAt(p, heightMeters, year);
    }

    private static double[][] triangle() {
        return new double[MAX_DEGREE + 1][MAX_DEGREE + 1];
    }

    private static MagneticField load() {
        try (InputStream in = MagneticField.class.getResourceAsStream(COEFFICIENT_FILE)) {
            if (in == null) {
                throw new IllegalStateException(COEFFICIENT_FILE + " is missing from the program");
            }
            return read(new Scanner(in, StandardCharsets.UTF_8).useLocale(Locale.ROOT));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Reads the epoch, then a line for each degree and order until the row of nines that ends the file. */
    private static MagneticField read(Scanner file) {
        MagneticField model = new MagneticField();
        model.epoch = file.nextDouble();
        file.nextLine();
        while (file.hasNextInt()) {
            int degree = file.nextInt();
            int order = file.nextInt();
            model.g[degree][order] = file.nextDouble();
            model.h[degree][order] = file.nextDouble();
            model.gChange[degree][order] = file.nextDouble();
            model.hChange[degree][order] = file.nextDouble();
        }
        return model;
    }

    private static double decimalYear(Instant when) {
        LocalDateTime t = LocalDateTime.ofInstant(when, ZoneOffset.UTC);
        LocalDateTime yearStart = t.toLocalDate().withDayOfYear(1).atStartOfDay();
        double secondsIntoYear = ChronoUnit.SECONDS.between(yearStart, t);
        double secondsInYear = ChronoUnit.SECONDS.between(yearStart, yearStart.plusYears(1));
        return t.getYear() + secondsIntoYear / secondsInYear;
    }

    private double declinationAt(Geo.Position p, double heightMeters, double year) {
        double heightKm = heightMeters / METERS_PER_KM;
        if (!(Math.abs(heightKm) <= MAX_HEIGHT_KM)) {
            heightKm = 0;
        }
        double lat = Math.toRadians(p.lat());
        double lon = Math.toRadians(p.lon());
        Geocentric point = geocentric(lat, heightKm);
        double colatitude = Math.PI / 2 - point.lat();
        double[][] legendre = triangle();
        double[][] slope = triangle();
        fillLegendre(colatitude, legendre, slope);

        double radial = 0;
        double polar = 0;
        double azimuthal = 0;
        double ratio = REFERENCE_RADIUS_KM / point.radiusKm();
        double scale = ratio * ratio;
        for (int n = 1; n <= MAX_DEGREE; n++) {
            scale *= ratio;
            for (int order = 0; order <= n; order++) {
                double cosTerm = Math.cos(order * lon);
                double sinTerm = Math.sin(order * lon);
                double gNow = g[n][order] + (year - epoch) * gChange[n][order];
                double hNow = h[n][order] + (year - epoch) * hChange[n][order];
                double alongMeridian = gNow * cosTerm + hNow * sinTerm;
                radial += (n + 1) * scale * alongMeridian * legendre[n][order];
                polar -= scale * alongMeridian * slope[n][order];
                azimuthal += scale * order * (gNow * sinTerm - hNow * cosTerm) * legendre[n][order];
            }
        }
        double east = azimuthal / Math.max(Math.sin(colatitude), MIN_SIN_COLATITUDE);
        double tilt = point.lat() - lat;
        double north = -polar * Math.cos(tilt) + radial * Math.sin(tilt);
        return Math.toDegrees(Math.atan2(east, north));
    }

    private static Geocentric geocentric(double lat, double heightKm) {
        double sinLat = Math.sin(lat);
        double primeVertical = SEMI_MAJOR_KM / Math.sqrt(1 - Geo.ECCENTRICITY_SQUARED * sinLat * sinLat);
        double horizontal = (primeVertical + heightKm) * Math.cos(lat);
        double vertical = (primeVertical * (1 - Geo.ECCENTRICITY_SQUARED) + heightKm) * sinLat;
        return new Geocentric(Math.hypot(horizontal, vertical), Math.atan2(vertical, horizontal));
    }

    /** Fills in the Schmidt semi-normalized Legendre functions and their slopes along the colatitude. */
    private static void fillLegendre(double colatitude, double[][] value, double[][] slope) {
        double cos = Math.cos(colatitude);
        double sin = Math.sin(colatitude);
        value[0][0] = 1;
        value[1][1] = sin;
        slope[1][1] = cos;
        for (int n = 2; n <= MAX_DEGREE; n++) {
            double k = Math.sqrt(1 - 1 / (2.0 * n));
            value[n][n] = k * sin * value[n - 1][n - 1];
            slope[n][n] = k * (cos * value[n - 1][n - 1] + sin * slope[n - 1][n - 1]);
        }
        for (int order = 0; order < MAX_DEGREE; order++) {
            for (int n = order + 1; n <= MAX_DEGREE; n++) {
                double previous = Math.sqrt((n - 1) * (n - 1) - order * order);
                double current = Math.sqrt(n * n - order * order);
                double twoBack = n >= 2 ? value[n - 2][order] : 0;
                double twoBackSlope = n >= 2 ? slope[n - 2][order] : 0;
                double along = cos * slope[n - 1][order] - sin * value[n - 1][order];
                value[n][order] = ((2 * n - 1) * cos * value[n - 1][order] - previous * twoBack) / current;
                slope[n][order] = ((2 * n - 1) * along - previous * twoBackSlope) / current;
            }
        }
    }
}
