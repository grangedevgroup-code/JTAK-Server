package org.jtak.util;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads and writes MGRS grid references. */
public final class Mgrs {
    private static final int SQUARE_METERS = 100_000;
    private static final int NORTHING_CYCLE_METERS = 2_000_000;
    private static final int SOUTHERN_FALSE_NORTHING_METERS = 10_000_000;
    private static final int BAND_HEIGHT_DEGREES = 8;
    private static final int LAST_ZONE = 60;
    private static final int MAX_DIGITS_PER_AXIS = 5;

    private static final String BANDS = "CDEFGHJKLMNPQRSTUVWX";
    private static final char FIRST_NORTHERN_BAND = 'N';
    // The column letters repeat every three zones, and the row letters start five later in even zones.
    private static final String[] COLUMNS = {"ABCDEFGH", "JKLMNPQR", "STUVWXYZ"};
    private static final String ROWS = "ABCDEFGHJKLMNPQRSTUV";
    private static final int EVEN_ZONE_ROW_OFFSET = 5;

    private static final Pattern REFERENCE = Pattern.compile(
            "(?<zone>\\d{1,2})(?<band>[C-HJ-NP-X])(?<column>[A-HJ-NP-Z])(?<row>[A-HJ-NP-V])(?<digits>\\d*)");

    private Mgrs() {
    }

    /** Whether text has the form of a grid reference, with or without spaces. */
    public static boolean looksLikeReference(String text) {
        return REFERENCE.matcher(compact(text)).matches();
    }

    /** The reference of a position to 1 m, or an empty string near the poles, where MGRS has no zones. */
    public static String format(double lat, double lon) {
        if (!Geo.isOnGlobe(lat, lon) || !Utm.covers(lat)) {
            return "";
        }
        Utm.GridPoint p = Utm.fromPosition(lat, lon);
        double northing = lat < 0 ? p.northing() + SOUTHERN_FALSE_NORTHING_METERS : p.northing();
        int band = Math.min((int) ((lat - Utm.SOUTH_LIMIT_DEGREES) / BAND_HEIGHT_DEGREES), BANDS.length() - 1);
        int column = (int) (p.easting() / SQUARE_METERS) - 1;
        int row = ((int) (northing / SQUARE_METERS) + rowOffset(p.zone())) % ROWS.length();
        return String.format(Locale.ROOT, "%d%c %c%c %05d %05d",
                p.zone(), BANDS.charAt(band), columnsOf(p.zone()).charAt(column), ROWS.charAt(row),
                (int) (p.easting() % SQUARE_METERS), (int) (northing % SQUARE_METERS));
    }

    /** The middle of the square a reference names, at any precision from 100 km to 1 m. */
    public static Geo.Position parse(String text) {
        Matcher m = REFERENCE.matcher(compact(text));
        if (!m.matches()) {
            throw new IllegalArgumentException("enter an MGRS reference such as 18S UJ 23478 06483");
        }
        int zone = Numbers.wholeNumber(m.group("zone"));
        String digits = m.group("digits");
        int digitsPerAxis = digits.length() / 2;
        if (zone < 1 || zone > LAST_ZONE || digits.length() % 2 != 0 || digitsPerAxis > MAX_DIGITS_PER_AXIS) {
            throw new IllegalArgumentException("an MGRS reference has a zone from 1 to " + LAST_ZONE + " and the same number "
                    + "of easting and northing digits, up to " + MAX_DIGITS_PER_AXIS + " each");
        }
        String columnLetter = m.group("column");
        int column = columnsOf(zone).indexOf(columnLetter);
        if (column < 0) {
            throw new IllegalArgumentException("the column letter " + columnLetter + " is not used in zone " + zone);
        }
        int row = Math.floorMod(ROWS.indexOf(m.group("row")) - rowOffset(zone), ROWS.length());
        double cellMeters = SQUARE_METERS / Math.pow(10, digitsPerAxis);
        double easting = (column + 1) * SQUARE_METERS + middleOf(digits.substring(0, digitsPerAxis), cellMeters);
        double rowNorthing = row * SQUARE_METERS + middleOf(digits.substring(digitsPerAxis), cellMeters);
        return Utm.toPosition(new Utm.GridPoint(zone, easting, northingInBand(rowNorthing, m.group("band").charAt(0))));
    }

    private static String compact(String text) {
        return text.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    private static String columnsOf(int zone) {
        return COLUMNS[(zone - 1) % COLUMNS.length];
    }

    private static int rowOffset(int zone) {
        return zone % 2 == 0 ? EVEN_ZONE_ROW_OFFSET : 0;
    }

    private static double middleOf(String digits, double cellMeters) {
        int cell = digits.isEmpty() ? 0 : Numbers.wholeNumber(digits);
        return cell * cellMeters + cellMeters / 2;
    }

    /** The northing of a row, moved by whole letter cycles until it lies inside its latitude band. */
    private static double northingInBand(double rowNorthing, char band) {
        double falseNorthing = band < FIRST_NORTHERN_BAND ? SOUTHERN_FALSE_NORTHING_METERS : 0;
        double bandSouth = Utm.SOUTH_LIMIT_DEGREES + BANDS.indexOf(band) * BAND_HEIGHT_DEGREES;
        double bandNorthing = Utm.meridianNorthing(bandSouth) + falseNorthing;
        double northing = rowNorthing;
        while (northing + SQUARE_METERS < bandNorthing) {
            northing += NORTHING_CYCLE_METERS;
        }
        return northing - falseNorthing;
    }
}
