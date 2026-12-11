package sk.lendak.geodesy;

/**
 * Geodeticke transformacie pre k. u. Lendak:
 * WGS84 (EPSG:4326) <-> Lokalny metricky system (m) <-> S-JTSK (EPSG:5514).
 */
public final class GeoProjection {

    public static final double ORIGIN_LAT = 49.2445;
    public static final double ORIGIN_LON = 20.3550;

    public static final double SJTSK_ORIGIN_Y = 325450.0;
    public static final double SJTSK_ORIGIN_X = 1179800.0;

    private static final double METERS_PER_DEG_LAT = 111215.0;
    private static final double METERS_PER_DEG_LON = 111320.0 * Math.cos(Math.toRadians(ORIGIN_LAT));
    private static final double CONVERGENCE_RAD = Math.toRadians(-4.85);

    private GeoProjection() {}

    public static double lonToLocalX(double lon) {
        return (lon - ORIGIN_LON) * METERS_PER_DEG_LON;
    }

    public static double latToLocalZ(double lat) {
        return -(lat - ORIGIN_LAT) * METERS_PER_DEG_LAT;
    }

    public static double localXToLon(double x) {
        return ORIGIN_LON + (x / METERS_PER_DEG_LON);
    }

    public static double localZToLat(double z) {
        return ORIGIN_LAT - (z / METERS_PER_DEG_LAT);
    }

    public static double localToSjtskY(double localX, double localZ) {
        double north = -localZ;
        double east = localX;
        double rotEast = east * Math.cos(CONVERGENCE_RAD) - north * Math.sin(CONVERGENCE_RAD);
        return SJTSK_ORIGIN_Y - rotEast;
    }

    public static double localToSjtskX(double localX, double localZ) {
        double north = -localZ;
        double east = localX;
        double rotNorth = east * Math.sin(CONVERGENCE_RAD) + north * Math.cos(CONVERGENCE_RAD);
        return SJTSK_ORIGIN_X - rotNorth;
    }

    public static int lonToTileX(double lon, int zoom) {
        return (int) Math.floor((lon + 180.0) / 360.0 * (1 << zoom));
    }

    public static int latToTileY(double lat, int zoom) {
        double rad = Math.toRadians(lat);
        return (int) Math.floor((1.0 - Math.log(Math.tan(rad) + 1.0 / Math.cos(rad)) / Math.PI) / 2.0 * (1 << zoom));
    }
}