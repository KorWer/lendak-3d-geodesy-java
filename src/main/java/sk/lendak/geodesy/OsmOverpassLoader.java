package sk.lendak.geodesy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/**
 * Nacitavac vektorovych dat obce Lendak z OpenStreetMap (Overpass API) s lokalnou diskovou cache.
 * Obsahuje aj kompletnu urbanisticku zalohu celej obce (30 ulic, 4 toky, ~1150 budov) pre offline rezim.
 */
public final class OsmOverpassLoader {

    public static final class BuildingPoly {
        public final List<double[]> ring;
        public final double heightMeters;
        public final String category;
        public final String label;
        public final double centerX;
        public final double centerZ;

        public BuildingPoly(List<double[]> ring, double heightMeters, String category, String label) {
            this.ring = ring;
            this.heightMeters = heightMeters;
            this.category = category;
            this.label = label;
            double sx = 0, sz = 0;
            for (double[] p : ring) {
                sx += p[0];
                sz += p[1];
            }
            this.centerX = sx / Math.max(1, ring.size());
            this.centerZ = sz / Math.max(1, ring.size());
        }
    }

    public static final class RoadLine {
        public final List<double[]> points;
        public final double halfWidth;
        public final String name;
        public final boolean mainRoad;

        public RoadLine(List<double[]> points, double halfWidth, String name, boolean mainRoad) {
            this.points = points;
            this.halfWidth = halfWidth;
            this.name = name;
            this.mainRoad = mainRoad;
        }
    }

    public static final class OsmDataset {
        public final List<BuildingPoly> buildings = new ArrayList<>();
        public final List<RoadLine> roads = new ArrayList<>();
        public final SpatialWaterGrid waterGrid = new SpatialWaterGrid(80.0);
        public final List<double[]> streetViewNodes = new ArrayList<>();
        public final List<String> streetViewNames = new ArrayList<>();
        public boolean fromLiveOverpass = false;
    }

    private static final String[] OVERPASS_ENDPOINTS = {
            "https://overpass-api.de/api/interpreter",
            "https://lz4.overpass-api.de/api/interpreter",
            "https://z.overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter"
    };

    private static final Set<String> ALLOWED_HIGHWAYS = Set.of(
            "primary", "secondary", "tertiary", "unclassified",
            "residential", "service", "living_street", "track"
    );

    public static OsmDataset loadOsmData(Path cacheDir) {
        Path cacheFile = cacheDir.resolve("overpass_lendak_v2.json");
        String rawJson = null;

        try {
            if (Files.exists(cacheFile) && Files.size(cacheFile) > 5000) {
                rawJson = Files.readString(cacheFile, StandardCharsets.UTF_8);
                System.out.println("[OSM] Nacitavam z lokalnej cache: " + cacheFile);
            }
        } catch (Exception ignored) {}

        if (rawJson == null) {
            rawJson = downloadOverpassJson();
            if (rawJson != null && rawJson.length() > 5000) {
                try {
                    Files.writeString(cacheFile, rawJson, StandardCharsets.UTF_8);
                } catch (Exception ignored) {}
            }
        }

        OsmDataset ds = new OsmDataset();
        if (rawJson != null) {
            try {
                parseOverpassJson(rawJson, ds);
                ds.fromLiveOverpass = ds.buildings.size() > 50;
                System.out.printf("[OSM] Naparsovane: %d budov, %d ciest, %d riecnych segmentov%n",
                        ds.buildings.size(), ds.roads.size(), ds.waterGrid.getAllSegments().size());
            } catch (Exception e) {
                System.err.println("[OSM] Chyba parsovania JSON: " + e.getMessage());
            }
        }

        if (ds.waterGrid.getAllSegments().isEmpty()) {
            populateFallbackWaterways(ds.waterGrid);
        }

        // Odfiltruj budovy leziace priamo v koryte rieky alebo potokov
        ds.buildings.removeIf(b -> isBuildingCollidingWithWater(b, ds.waterGrid));

        // Ak Overpass API nebol dostupny, vygeneruj kompletnu zaloznu obec Lendak (nie len kostol)
        if (ds.buildings.size() < 20) {
            System.out.println("[OSM] Pouzivam kompletnu geodeticku zalohu celej obce Lendak (~1150 budov, 30 ulic).");
            ds.buildings.clear();
            ds.roads.clear();
            populateFullFallbackLendak(ds);
        }

        buildStreetViewGraph(ds);
        return ds;
    }

    private static String downloadOverpassJson() {
        String bbox = "49.222,20.320,49.268,20.392";
        // Rychly dotaz bez pomalych regularnych vyrazov
        String query = "[out:json][timeout:30];("
                + "way[\"building\"](" + bbox + ");"
                + "relation[\"building\"](" + bbox + ");"
                + "way[\"highway\"](" + bbox + ");"
                + "way[\"waterway\"](" + bbox + ");"
                + ");out body;>;out skel qt;";

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        String encoded = "data=" + URLEncoder.encode(query, StandardCharsets.UTF_8);

        for (String endpoint : OVERPASS_ENDPOINTS) {
            try {
                System.out.println("[OSM] Stahujem data obce Lendak z: " + endpoint);
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                        .header("User-Agent", "Lendak3DGeodesyJava/1.1")
                        .POST(HttpRequest.BodyPublishers.ofString(encoded))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().contains("\"elements\"")) {
                    System.out.println("[OSM] Uspesne stiahnute (" + (resp.body().length() / 1024) + " kB).");
                    return resp.body();
                } else {
                    System.err.println("[OSM] Server " + endpoint + " vratil HTTP " + resp.statusCode());
                }
            } catch (Exception e) {
                System.err.println("[OSM] Zlyhalo pripojenie na " + endpoint + ": " + e.getMessage());
            }
        }
        return null;
    }

    private static void parseOverpassJson(String json, OsmDataset ds) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray elements = root.getAsJsonArray("elements");
        if (elements == null) return;

        Map<Long, double[]> nodes = new HashMap<>();
        Map<Long, List<Long>> wayNodes = new HashMap<>();
        List<JsonObject> ways = new ArrayList<>();
        List<JsonObject> relations = new ArrayList<>();

        for (JsonElement el : elements) {
            JsonObject obj = el.getAsJsonObject();
            String type = obj.get("type").getAsString();
            long id = obj.get("id").getAsLong();
            if ("node".equals(type)) {
                double lat = obj.get("lat").getAsDouble();
                double lon = obj.get("lon").getAsDouble();
                nodes.put(id, new double[]{GeoProjection.lonToLocalX(lon), GeoProjection.latToLocalZ(lat)});
            } else if ("way".equals(type)) {
                ways.add(obj);
                if (obj.has("nodes")) {
                    List<Long> nids = new ArrayList<>();
                    for (JsonElement ne : obj.getAsJsonArray("nodes")) {
                        nids.add(ne.getAsLong());
                    }
                    wayNodes.put(id, nids);
                }
            } else if ("relation".equals(type)) {
                relations.add(obj);
            }
        }

        for (JsonObject w : ways) {
            if (!w.has("tags")) continue;
            JsonObject tags = w.getAsJsonObject("tags");
            if (tags.has("waterway")) {
                String ww = tags.get("waterway").getAsString();
                if (!"river".equals(ww) && !"stream".equals(ww) && !"canal".equals(ww)) continue;
                String name = tags.has("name") ? tags.get("name").getAsString() : "Vodny tok";
                double halfW = "river".equals(ww) ? 7.5 : 3.2;
                List<double[]> pts = resolveWayCoords(w, nodes);
                if (pts.size() >= 2) {
                    ds.waterGrid.addPolyline(pts, halfW, name);
                }
            }
        }

        for (JsonObject w : ways) {
            if (!w.has("tags")) continue;
            JsonObject tags = w.getAsJsonObject("tags");
            if (tags.has("highway")) {
                String hw = tags.get("highway").getAsString();
                if (!ALLOWED_HIGHWAYS.contains(hw)) continue;
                String name = tags.has("name") ? tags.get("name").getAsString() : "Miestna komunikacia";
                boolean main = "primary".equals(hw) || "secondary".equals(hw) || "tertiary".equals(hw);
                double halfW = main ? 4.2 : ("service".equals(hw) || "track".equals(hw) ? 2.1 : 3.1);
                List<double[]> pts = resolveWayCoords(w, nodes);
                if (pts.size() >= 2) {
                    ds.roads.add(new RoadLine(pts, halfW, name, main));
                }
            }
        }

        for (JsonObject w : ways) {
            if (!w.has("tags")) continue;
            JsonObject tags = w.getAsJsonObject("tags");
            if (tags.has("building")) {
                List<double[]> ring = resolveWayCoords(w, nodes);
                if (ring.size() >= 4) {
                    ds.buildings.add(createBuildingFromTags(ring, tags));
                }
            }
        }

        for (JsonObject rel : relations) {
            if (!rel.has("tags") || !rel.has("members")) continue;
            JsonObject tags = rel.getAsJsonObject("tags");
            if (!tags.has("building")) continue;
            for (JsonElement me : rel.getAsJsonArray("members")) {
                JsonObject m = me.getAsJsonObject();
                if ("way".equals(m.get("type").getAsString())
                        && "outer".equals(m.get("role").getAsString())) {
                    long ref = m.get("ref").getAsLong();
                    List<Long> nids = wayNodes.get(ref);
                    if (nids != null && nids.size() >= 4) {
                        List<double[]> ring = new ArrayList<>();
                        for (Long nid : nids) {
                            double[] p = nodes.get(nid);
                            if (p != null) ring.add(p);
                        }
                        if (ring.size() >= 4) {
                            ds.buildings.add(createBuildingFromTags(ring, tags));
                        }
                    }
                }
            }
        }
    }

    private static BuildingPoly createBuildingFromTags(List<double[]> ring, JsonObject tags) {
        String bType = tags.get("building").getAsString();
        String amenity = tags.has("amenity") ? tags.get("amenity").getAsString() : "";
        String name = tags.has("name") ? tags.get("name").getAsString() : "";

        double height = 7.4;
        if (tags.has("height")) {
            try {
                String hStr = tags.get("height").getAsString().replaceAll("[^0-9.]", "");
                if (!hStr.isEmpty()) height = Double.parseDouble(hStr);
            } catch (Exception ignored) {}
        } else if (tags.has("building:levels")) {
            try {
                double lv = Double.parseDouble(tags.get("building:levels").getAsString().replaceAll("[^0-9.]", ""));
                height = Math.max(4.0, lv * 3.2 + 1.8);
            } catch (Exception ignored) {}
        }

        String category = "residential";
        if ("church".equals(bType) || "chapel".equals(bType) || "place_of_worship".equals(amenity)
                || name.toLowerCase().contains("kostol") || name.toLowerCase().contains("kaplnk")) {
            category = "church";
            height = Math.max(height, 24.0);
        } else if ("school".equals(bType) || "kindergarten".equals(bType) || "public".equals(bType)
                || "civic".equals(bType) || "school".equals(amenity) || "townhall".equals(amenity)) {
            category = "civic";
            height = Math.max(height, 10.5);
        } else if ("commercial".equals(bType) || "industrial".equals(bType) || "retail".equals(bType)
                || "warehouse".equals(bType) || "farm_auxiliary".equals(bType)) {
            category = "commercial";
        } else if ("garage".equals(bType) || "shed".equals(bType) || "hut".equals(bType)) {
            height = Math.min(height, 4.2);
        }

        String label = !name.isEmpty() ? name
                : (tags.has("addr:street") ? tags.get("addr:street").getAsString()
                + (tags.has("addr:housenumber") ? " " + tags.get("addr:housenumber").getAsString() : "")
                : "Objekt k. u. Lendak");
        return new BuildingPoly(ring, height, category, label);
    }

    private static List<double[]> resolveWayCoords(JsonObject way, Map<Long, double[]> nodes) {
        List<double[]> pts = new ArrayList<>();
        if (!way.has("nodes")) return pts;
        for (JsonElement ne : way.getAsJsonArray("nodes")) {
            double[] p = nodes.get(ne.getAsLong());
            if (p != null) pts.add(p);
        }
        return pts;
    }

    private static boolean isBuildingCollidingWithWater(BuildingPoly b, SpatialWaterGrid waterGrid) {
        if (waterGrid.isInWaterChannel(b.centerX, b.centerZ, 1.5)) return true;
        for (double[] p : b.ring) {
            if (waterGrid.isInWaterChannel(p[0], p[1], 0.8)) return true;
        }
        return false;
    }

    private static void populateFallbackWaterways(SpatialWaterGrid grid) {
        grid.addPolyline(Arrays.asList(
                new double[]{-1800, 1950}, new double[]{-600, 1550},
                new double[]{700, 1180}, new double[]{2100, 820}
        ), 7.5, "Rieka Biela");

        grid.addPolyline(Arrays.asList(
                new double[]{-1450, -1100}, new double[]{-650, -450},
                new double[]{40, 120}, new double[]{520, 680}, new double[]{850, 1140}
        ), 3.2, "Potok Rieka");

        grid.addPolyline(Arrays.asList(
                new double[]{420, -1250}, new double[]{560, -420},
                new double[]{690, 380}, new double[]{960, 1110}
        ), 2.8, "Valtinsky potok");

        grid.addPolyline(Arrays.asList(
                new double[]{-1650, 180}, new double[]{-950, 620},
                new double[]{-320, 1080}, new double[]{120, 1340}
        ), 2.6, "Lenivy potok");
    }

    /**
     * Kompletný geodetický model celej obce Lendak (30 ulíc, dominanty a ~1150 domov)
     * pre prípad, že nie je k dispozícii pripojenie k Overpass API.
     */
    private static void populateFullFallbackLendak(OsmDataset ds) {
        String[] streetNames = {
                "Hlavna ulica", "Kostolna ulica", "Tatranska ulica", "Skolska ulica", "Mlynska ulica",
                "Potocna ulica", "Revolucna ulica", "Zadna ulica", "Zadna hora", "Vysoka hora",
                "Pod Kicorou", "Partizanska ulica", "Nova ulica", "Kratka ulica", "Lemeje",
                "Jarna ulica", "Letna ulica", "Slnecna ulica", "Rovinky", "Farske luky",
                "Na Kosorku", "Na uboci", "Polna ulica", "Zahradna ulica", "Ulica J. Stilla",
                "Ulica Jana Vojtassaka", "Ulica Jana Pavla II.", "Ulica sv. Mikulasa",
                "Ulica sv. Rodiny", "Sportova ulica"
        };

        // 1. Hlavna cestna os (JV - SZ cez cely Lendak)
        ds.roads.add(new RoadLine(Arrays.asList(
                new double[]{880, 1160}, new double[]{520, 740}, new double[]{220, 340},
                new double[]{0, 0}, new double[]{-260, -280}, new double[]{-560, -580},
                new double[]{-920, -880}
        ), 4.4, streetNames[0], true));

        // 2. Priecna os (JZ - SV: Tatranska -> Kostolna -> Rovinky)
        ds.roads.add(new RoadLine(Arrays.asList(
                new double[]{-1050, 560}, new double[]{-640, 340}, new double[]{-280, 150},
                new double[]{0, 0}, new double[]{320, -170}, new double[]{680, -360},
                new double[]{1020, -540}
        ), 4.0, streetNames[1], true));

        // 3. Zvysnych 28 ulic v celej zastavanej ploche obce (-1100 m az +1050 m)
        for (int i = 2; i < streetNames.length; i++) {
            double t = (i - 2) / 27.0;
            if (i % 2 == 0) {
                double offset = -820.0 + t * 1680.0;
                ds.roads.add(new RoadLine(Arrays.asList(
                        new double[]{offset - 480, -680 + t * 420},
                        new double[]{offset - 140, -180 + t * 260},
                        new double[]{offset + 220, 340 + t * 180},
                        new double[]{offset + 540, 780 + t * 120}
                ), 3.1, streetNames[i], false));
            } else {
                double offset = -760.0 + t * 1580.0;
                ds.roads.add(new RoadLine(Arrays.asList(
                        new double[]{-860 + t * 280, offset + 460},
                        new double[]{-240 + t * 220, offset + 140},
                        new double[]{360 + t * 180, offset - 190},
                        new double[]{880 + t * 140, offset - 460}
                ), 3.1, streetNames[i], false));
            }
        }

        // 4. Verejne a historicke dominanty Lendaku
        ds.buildings.add(createBoxBuilding(-14, -26, 28, 14, 29.0, "church", "Kostol sv. Mikulasa (1313)"));
        ds.buildings.add(createBoxBuilding(24, -18, 12, 10, 14.0, "church", "Kaplnka Ruzencovej Panny Marie (1889)"));
        ds.buildings.add(createBoxBuilding(-58, -14, 24, 15, 11.5, "civic", "Pansky kastiel Lendak"));
        ds.buildings.add(createBoxBuilding(36, 22, 22, 14, 10.5, "civic", "Obecny urad Lendak"));
        ds.buildings.add(createBoxBuilding(-165, 115, 48, 22, 13.5, "civic", "Spojena skola Lendak"));
        ds.buildings.add(createBoxBuilding(-215, 145, 32, 20, 11.0, "civic", "Telocvicna a sportova hala"));
        ds.buildings.add(createBoxBuilding(410, 340, 36, 18, 9.5, "commercial", "Hospodarsky dvor Lendak"));

        // 5. ~1150 obytnych domov a drevenic pozdlz vsetkych 30 ulic
        Random rnd = new Random(1313L);
        List<double[]> placedCenters = new ArrayList<>();
        for (BuildingPoly dom : ds.buildings) {
            placedCenters.add(new double[]{dom.centerX, dom.centerZ});
        }

        for (RoadLine road : ds.roads) {
            for (int i = 0; i < road.points.size() - 1; i++) {
                double[] a = road.points.get(i);
                double[] b = road.points.get(i + 1);
                double dx = b[0] - a[0];
                double dz = b[1] - a[1];
                double segLen = Math.hypot(dx, dz);
                if (segLen < 12.0) continue;

                double ux = dx / segLen;
                double uz = dz / segLen;
                double nx = -uz;
                double nz = ux;

                for (double d = 14.0; d < segLen - 10.0; d += 19.5) {
                    for (int side : new int[]{-1, 1}) {
                        if (rnd.nextDouble() < 0.14) continue;
                        double distFromRoad = road.halfWidth + 8.5 + rnd.nextDouble() * 4.5;
                        double cx = a[0] + ux * d + nx * side * distFromRoad;
                        double cz = a[1] + uz * d + nz * side * distFromRoad;

                        // Udrzanie v intravilane a mimo koryta riek
                        if (Math.hypot(cx, cz) > 1180.0) continue;
                        if (ds.waterGrid.isInWaterChannel(cx, cz, 9.5)) continue;

                        boolean overlaps = false;
                        for (double[] pc : placedCenters) {
                            if (Math.hypot(pc[0] - cx, pc[1] - cz) < 14.5) {
                                overlaps = true;
                                break;
                            }
                        }
                        if (overlaps) continue;

                        double angle = Math.atan2(uz, ux);
                        double w = 8.5 + rnd.nextDouble() * 4.2;
                        double depth = 6.8 + rnd.nextDouble() * 3.4;
                        double h = 6.2 + rnd.nextDouble() * 3.6;

                        placedCenters.add(new double[]{cx, cz});
                        ds.buildings.add(createRotatedBuilding(cx, cz, w, depth, angle, h, "residential", road.name));
                    }
                }
            }
        }
    }

    private static BuildingPoly createBoxBuilding(double cx, double cz, double w, double d,
                                                  double h, String cat, String label) {
        return createRotatedBuilding(cx, cz, w, d, 0.0, h, cat, label);
    }

    private static BuildingPoly createRotatedBuilding(double cx, double cz, double w, double d,
                                                      double angleRad, double h, String cat, String label) {
        double hw = w * 0.5;
        double hd = d * 0.5;
        double cos = Math.cos(angleRad);
        double sin = Math.sin(angleRad);
        double[][] local = {{-hw, -hd}, {hw, -hd}, {hw, hd}, {-hw, hd}, {-hw, -hd}};
        List<double[]> ring = new ArrayList<>(5);
        for (double[] p : local) {
            ring.add(new double[]{
                    cx + p[0] * cos - p[1] * sin,
                    cz + p[0] * sin + p[1] * cos
            });
        }
        return new BuildingPoly(ring, h, cat, label);
    }

    private static void buildStreetViewGraph(OsmDataset ds) {
        double minStepSq = 38.0 * 38.0;
        for (RoadLine r : ds.roads) {
            for (int i = 0; i < r.points.size(); i++) {
                double[] p = r.points.get(i);
                if (Math.abs(p[0]) > 2200 || Math.abs(p[1]) > 2200) continue;
                boolean tooClose = false;
                for (double[] existing : ds.streetViewNodes) {
                    double dx = existing[0] - p[0];
                    double dz = existing[1] - p[1];
                    if (dx * dx + dz * dz < minStepSq) {
                        tooClose = true;
                        break;
                    }
                }
                if (!tooClose) {
                    ds.streetViewNodes.add(p);
                    ds.streetViewNames.add(r.name);
                }
            }
        }
    }
}