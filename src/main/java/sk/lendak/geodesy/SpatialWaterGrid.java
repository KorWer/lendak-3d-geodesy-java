package sk.lendak.geodesy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Priestorova hash mriezka O(1) pre vodne toky (rieka Biela, potok Rieka, Valtinsky, Lenivy potok).
 * Umoznuje okamzite vyhlbenie koryt v terene aj hydro-kolizny filter budov bez zamrznutia UI.
 */
public final class SpatialWaterGrid {

    public static final class WaterSegment {
        public final double x1, z1, x2, z2;
        public final double halfWidth;
        public final String name;

        public WaterSegment(double x1, double z1, double x2, double z2, double halfWidth, String name) {
            this.x1 = x1;
            this.z1 = z1;
            this.x2 = x2;
            this.z2 = z2;
            this.halfWidth = halfWidth;
            this.name = name;
        }
    }

    public static final class WaterHit {
        public final double distanceToCenter;
        public final double halfWidth;
        public final String name;

        public WaterHit(double distanceToCenter, double halfWidth, String name) {
            this.distanceToCenter = distanceToCenter;
            this.halfWidth = halfWidth;
            this.name = name;
        }
    }

    private final double cellSize;
    private final Map<Long, List<WaterSegment>> cells = new HashMap<>();
    private final List<WaterSegment> allSegments = new ArrayList<>();

    public SpatialWaterGrid(double cellSizeMeters) {
        this.cellSize = cellSizeMeters;
    }

    public void addPolyline(List<double[]> pts, double halfWidth, String name) {
        for (int i = 0; i < pts.size() - 1; i++) {
            double[] a = pts.get(i);
            double[] b = pts.get(i + 1);
            WaterSegment seg = new WaterSegment(a[0], a[1], b[0], b[1], halfWidth, name);
            allSegments.add(seg);

            double pad = halfWidth + 20.0;
            int minCx = (int) Math.floor((Math.min(a[0], b[0]) - pad) / cellSize);
            int maxCx = (int) Math.floor((Math.max(a[0], b[0]) + pad) / cellSize);
            int minCz = (int) Math.floor((Math.min(a[1], b[1]) - pad) / cellSize);
            int maxCz = (int) Math.floor((Math.max(a[1], b[1]) + pad) / cellSize);

            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    long key = pack(cx, cz);
                    cells.computeIfAbsent(key, k -> new ArrayList<>()).add(seg);
                }
            }
        }
    }

    public List<WaterSegment> getAllSegments() {
        return allSegments;
    }

    public WaterHit queryNearest(double x, double z) {
        int cx = (int) Math.floor(x / cellSize);
        int cz = (int) Math.floor(z / cellSize);

        WaterSegment bestSeg = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                List<WaterSegment> list = cells.get(pack(cx + dx, cz + dz));
                if (list == null) continue;
                for (WaterSegment s : list) {
                    double dSq = distSqPointToSegment(x, z, s.x1, s.z1, s.x2, s.z2);
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        bestSeg = s;
                    }
                }
            }
        }
        if (bestSeg == null) return null;
        return new WaterHit(Math.sqrt(bestDistSq), bestSeg.halfWidth, bestSeg.name);
    }

    public boolean isInWaterChannel(double x, double z, double safetyMargin) {
        WaterHit hit = queryNearest(x, z);
        return hit != null && hit.distanceToCenter < (hit.halfWidth + safetyMargin);
    }

    private static double distSqPointToSegment(double px, double pz, double x1, double z1, double x2, double z2) {
        double vx = x2 - x1;
        double vz = z2 - z1;
        double wx = px - x1;
        double wz = pz - z1;
        double lenSq = vx * vx + vz * vz;
        double t = (lenSq > 1e-9) ? Math.max(0.0, Math.min(1.0, (wx * vx + wz * vz) / lenSq)) : 0.0;
        double projX = x1 + t * vx;
        double projZ = z1 + t * vz;
        double dx = px - projX;
        double dz = pz - projZ;
        return dx * dx + dz * dz;
    }

    private static long pack(int cx, int cz) {
        return (((long) cx) << 32) ^ (cz & 0xffffffffL);
    }
}