package sk.lendak.geodesy;

import java.util.List;
import java.util.Random;

/**
 * Generator zlucenych 3D geometrii mimo hlavneho vykreslovacieho vlakna.
 * Vytvara 4 davkove buffery: Teren (DMR 5.0), Budovy (so soklami a strechami), Cesty+Voda a Lesy.
 */
public final class MeshBuilder {

    public static final class FloatList {
        private float[] data = new float[65536];
        private int size = 0;

        public void addVertex(float x, float y, float z, float nx, float ny, float nz,
                              float r, float g, float b, float type) {
            if (size + 10 > data.length) {
                float[] next = new float[data.length * 2];
                System.arraycopy(data, 0, next, 0, size);
                data = next;
            }
            data[size++] = x;
            data[size++] = y;
            data[size++] = z;
            data[size++] = nx;
            data[size++] = ny;
            data[size++] = nz;
            data[size++] = r;
            data[size++] = g;
            data[size++] = b;
            data[size++] = type;
        }

        public void addTriangle(float[] p1, float[] p2, float[] p3,
                                float r, float g, float b, float type) {
            float ux = p2[0] - p1[0], uy = p2[1] - p1[1], uz = p2[2] - p1[2];
            float vx = p3[0] - p1[0], vy = p3[1] - p1[1], vz = p3[2] - p1[2];
            float nx = uy * vz - uz * vy;
            float ny = uz * vx - ux * vz;
            float nz = ux * vy - uy * vx;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1e-6f) {
                nx /= len; ny /= len; nz /= len;
            } else {
                nx = 0; ny = 1; nz = 0;
            }
            addVertex(p1[0], p1[1], p1[2], nx, ny, nz, r, g, b, type);
            addVertex(p2[0], p2[1], p2[2], nx, ny, nz, r, g, b, type);
            addVertex(p3[0], p3[1], p3[2], nx, ny, nz, r, g, b, type);
        }

        public float[] toArray() {
            float[] out = new float[size];
            System.arraycopy(data, 0, out, 0, size);
            return out;
        }
    }

    public static final class BuiltSceneBuffers {
        public float[] terrainVerts;
        public float[] buildingVerts;
        public float[] roadsAndWaterVerts;
        public float[] treesVerts;
    }

    public static BuiltSceneBuffers buildAllBuffers(DemTerrainLoader.TerrainModel terrain, OsmOverpassLoader.OsmDataset osm) {
        BuiltSceneBuffers out = new BuiltSceneBuffers();
        out.terrainVerts = buildTerrainMesh(terrain);
        out.buildingVerts = buildBuildingsMesh(terrain, osm.buildings);
        out.roadsAndWaterVerts = buildRoadsAndWaterMesh(terrain, osm.roads, osm.waterGrid);
        out.treesVerts = buildForestMesh(terrain, osm.waterGrid);
        return out;
    }

    private static float[] buildTerrainMesh(DemTerrainLoader.TerrainModel t) {
        FloatList fl = new FloatList();
        int res = t.res;
        double half = t.sizeMeters * 0.5;
        double step = t.sizeMeters / (res - 1);

        for (int r = 0; r < res - 1; r++) {
            double z0 = -half + r * step;
            double z1 = z0 + step;
            for (int c = 0; c < res - 1; c++) {
                double x0 = -half + c * step;
                double x1 = x0 + step;

                float y00 = (float) (t.heights[r * res + c] - DemTerrainLoader.BASE_ELEVATION);
                float y10 = (float) (t.heights[r * res + (c + 1)] - DemTerrainLoader.BASE_ELEVATION);
                float y01 = (float) (t.heights[(r + 1) * res + c] - DemTerrainLoader.BASE_ELEVATION);
                float y11 = (float) (t.heights[(r + 1) * res + (c + 1)] - DemTerrainLoader.BASE_ELEVATION);

                float[] p00 = {(float) x0, y00, (float) z0};
                float[] p10 = {(float) x1, y10, (float) z0};
                float[] p01 = {(float) x0, y01, (float) z1};
                float[] p11 = {(float) x1, y11, (float) z1};

                fl.addTriangle(p00, p01, p10, 0.25f, 0.45f, 0.22f, 0.0f);
                fl.addTriangle(p10, p01, p11, 0.25f, 0.45f, 0.22f, 0.0f);
            }
        }
        return fl.toArray();
    }

    private static float[] buildBuildingsMesh(DemTerrainLoader.TerrainModel terrain, List<OsmOverpassLoader.BuildingPoly> buildings) {
        FloatList fl = new FloatList();
        Random rnd = new Random(1313L);

        for (OsmOverpassLoader.BuildingPoly b : buildings) {
            List<double[]> ring = b.ring;
            if (ring.size() < 4) continue;

            double signedArea = 0.0;
            for (int i = 0; i < ring.size() - 1; i++) {
                double[] a = ring.get(i);
                double[] c = ring.get(i + 1);
                signedArea += (a[0] * c[1] - c[0] * a[1]);
            }

            double centerBaseY = terrain.sampleLocalY(b.centerX, b.centerZ, 1.0);
            double minCornerY = centerBaseY;
            for (double[] p : ring) {
                minCornerY = Math.min(minCornerY, terrain.sampleLocalY(p[0], p[1], 1.0));
            }
            float basePlinthY = (float) (minCornerY - 2.5);
            float eaveY = (float) (centerBaseY + b.heightMeters * 0.72);
            float ridgeY = (float) (centerBaseY + b.heightMeters);

            float wr, wg, wb, rr, rg, rb;
            if ("church".equals(b.category)) {
                wr = 0.94f; wg = 0.92f; wb = 0.86f;
                rr = 0.58f; rg = 0.18f; rb = 0.14f;
            } else if ("civic".equals(b.category)) {
                wr = 0.88f; wg = 0.85f; wb = 0.76f;
                rr = 0.62f; rg = 0.24f; rb = 0.18f;
            } else if ("commercial".equals(b.category)) {
                wr = 0.76f; wg = 0.78f; wb = 0.80f;
                rr = 0.36f; rg = 0.40f; rb = 0.44f;
            } else {
                float tone = 0.82f + rnd.nextFloat() * 0.14f;
                wr = tone; wg = tone * 0.97f; wb = tone * 0.91f;
                if (rnd.nextBoolean()) {
                    rr = 0.65f + rnd.nextFloat() * 0.12f;
                    rg = 0.23f + rnd.nextFloat() * 0.06f;
                    rb = 0.17f + rnd.nextFloat() * 0.05f;
                } else {
                    rr = 0.26f + rnd.nextFloat() * 0.08f;
                    rg = 0.28f + rnd.nextFloat() * 0.08f;
                    rb = 0.31f + rnd.nextFloat() * 0.08f;
                }
            }

            float[] apex = {(float) b.centerX, ridgeY, (float) b.centerZ};

            for (int i = 0; i < ring.size() - 1; i++) {
                double[] pA = signedArea < 0 ? ring.get(i) : ring.get(i + 1);
                double[] pB = signedArea < 0 ? ring.get(i + 1) : ring.get(i);

                float[] b0 = {(float) pA[0], basePlinthY, (float) pA[1]};
                float[] b1 = {(float) pB[0], basePlinthY, (float) pB[1]};
                float[] t0 = {(float) pA[0], eaveY, (float) pA[1]};
                float[] t1 = {(float) pB[0], eaveY, (float) pB[1]};

                fl.addTriangle(b0, b1, t1, wr, wg, wb, 1.0f);
                fl.addTriangle(b0, t1, t0, wr, wg, wb, 1.0f);
                fl.addTriangle(t0, t1, apex, rr, rg, rb, 1.0f);
            }
        }
        return fl.toArray();
    }

    private static float[] buildRoadsAndWaterMesh(DemTerrainLoader.TerrainModel terrain,
                                                  List<OsmOverpassLoader.RoadLine> roads,
                                                  SpatialWaterGrid waterGrid) {
        FloatList fl = new FloatList();

        for (OsmOverpassLoader.RoadLine road : roads) {
            float rr = road.mainRoad ? 0.20f : 0.27f;
            float rg = road.mainRoad ? 0.21f : 0.28f;
            float rb = road.mainRoad ? 0.23f : 0.30f;
            addRibbon(fl, terrain, road.points, road.halfWidth, 0.22, rr, rg, rb, 2.0f);
        }

        for (SpatialWaterGrid.WaterSegment seg : waterGrid.getAllSegments()) {
            double dx = seg.x2 - seg.x1;
            double dz = seg.z2 - seg.z1;
            double len = Math.hypot(dx, dz);
            if (len < 0.5) continue;
            double nx = -dz / len * seg.halfWidth;
            double nz = dx / len * seg.halfWidth;

            float y1 = (float) (terrain.sampleLocalY(seg.x1, seg.z1, 1.0) + 0.35);
            float y2 = (float) (terrain.sampleLocalY(seg.x2, seg.z2, 1.0) + 0.35);

            float[] aL = {(float) (seg.x1 + nx), y1, (float) (seg.z1 + nz)};
            float[] aR = {(float) (seg.x1 - nx), y1, (float) (seg.z1 - nz)};
            float[] bL = {(float) (seg.x2 + nx), y2, (float) (seg.z2 + nz)};
            float[] bR = {(float) (seg.x2 - nx), y2, (float) (seg.z2 - nz)};

            fl.addTriangle(aL, bL, bR, 0.08f, 0.38f, 0.62f, 3.0f);
            fl.addTriangle(aL, bR, aR, 0.08f, 0.38f, 0.62f, 3.0f);
        }

        return fl.toArray();
    }

    private static void addRibbon(FloatList fl, DemTerrainLoader.TerrainModel terrain,
                                  List<double[]> pts, double halfW, double yOffset,
                                  float r, float g, float b, float type) {
        for (int i = 0; i < pts.size() - 1; i++) {
            double[] a = pts.get(i);
            double[] c = pts.get(i + 1);
            double dx = c[0] - a[0];
            double dz = c[1] - a[1];
            double len = Math.hypot(dx, dz);
            if (len < 0.5) continue;
            double nx = -dz / len * halfW;
            double nz = dx / len * halfW;

            float ya = (float) (terrain.sampleLocalY(a[0], a[1], 1.0) + yOffset);
            float yc = (float) (terrain.sampleLocalY(c[0], c[1], 1.0) + yOffset);

            float[] p1 = {(float) (a[0] + nx), ya, (float) (a[1] + nz)};
            float[] p2 = {(float) (a[0] - nx), ya, (float) (a[1] - nz)};
            float[] p3 = {(float) (c[0] + nx), yc, (float) (c[1] + nz)};
            float[] p4 = {(float) (c[0] - nx), yc, (float) (c[1] - nz)};

            fl.addTriangle(p1, p3, p4, r, g, b, type);
            fl.addTriangle(p1, p4, p2, r, g, b, type);
        }
    }

    private static float[] buildForestMesh(DemTerrainLoader.TerrainModel terrain, SpatialWaterGrid waterGrid) {
        FloatList fl = new FloatList();
        Random rnd = new Random(2026L);
        double half = terrain.sizeMeters * 0.48;

        int placed = 0;
        for (int attempt = 0; attempt < 9000 && placed < 2400; attempt++) {
            double x = (rnd.nextDouble() * 2.0 - 1.0) * half;
            double z = (rnd.nextDouble() * 2.0 - 1.0) * half;
            double elev = terrain.sampleElevation(x, z);

            boolean inVillageCore = Math.hypot(x, z) < 920.0;
            if (inVillageCore && elev < 825.0) continue;
            if (elev > 1230.0) continue;
            if (waterGrid.isInWaterChannel(x, z, 6.0)) continue;

            float baseY = (float) (elev - DemTerrainLoader.BASE_ELEVATION - 0.3);
            float h = 11.0f + rnd.nextFloat() * 9.0f;
            float rad = 2.6f + rnd.nextFloat() * 1.6f;

            float[] top = {(float) x, baseY + h, (float) z};
            float[] c0 = {(float) (x - rad), baseY + 2.0f, (float) (z - rad)};
            float[] c1 = {(float) (x + rad), baseY + 2.0f, (float) (z - rad)};
            float[] c2 = {(float) (x + rad), baseY + 2.0f, (float) (z + rad)};
            float[] c3 = {(float) (x - rad), baseY + 2.0f, (float) (z + rad)};

            float g = 0.22f + rnd.nextFloat() * 0.10f;
            fl.addTriangle(c0, c1, top, 0.08f, g, 0.10f, 4.0f);
            fl.addTriangle(c1, c2, top, 0.07f, g * 0.92f, 0.09f, 4.0f);
            fl.addTriangle(c2, c3, top, 0.08f, g, 0.10f, 4.0f);
            fl.addTriangle(c3, c0, top, 0.09f, g * 1.05f, 0.11f, 4.0f);
            placed++;
        }
        return fl.toArray();
    }
}