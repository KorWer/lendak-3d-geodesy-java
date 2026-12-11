package sk.lendak.geodesy;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

/**
 * Viacvlaknovy nacitavac vyskoveho modelu terenu (AWS Terrarium DEM z14) s lokalnou diskovou cache.
 * Pokryva oblast 7.0 x 7.0 km okolo obce Lendak vratane upatia Belianskych Tatier a udolia Bielej.
 */
public final class DemTerrainLoader {

    public static final double TERRAIN_SIZE_M = 7000.0;
    public static final int GRID_RES = 320;
    public static final double BASE_ELEVATION = 720.0;

    private static final int DEM_ZOOM = 14;
    private static final String TERRARIUM_URL = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/%d/%d/%d.png";

    public static final class TerrainModel {
        public final int res;
        public final double sizeMeters;
        public final float[] heights;
        public final boolean[] carvedRiver;
        public final boolean fromRealDem;

        public TerrainModel(int res, double sizeMeters, float[] heights, boolean[] carvedRiver, boolean fromRealDem) {
            this.res = res;
            this.sizeMeters = sizeMeters;
            this.heights = heights;
            this.carvedRiver = carvedRiver;
            this.fromRealDem = fromRealDem;
        }

        public double sampleElevation(double x, double z) {
            double half = sizeMeters * 0.5;
            double u = (x + half) / sizeMeters * (res - 1);
            double v = (z + half) / sizeMeters * (res - 1);
            int c0 = Math.max(0, Math.min(res - 2, (int) Math.floor(u)));
            int r0 = Math.max(0, Math.min(res - 2, (int) Math.floor(v)));
            double tx = Math.max(0.0, Math.min(1.0, u - c0));
            double tz = Math.max(0.0, Math.min(1.0, v - r0));

            double h00 = heights[r0 * res + c0];
            double h10 = heights[r0 * res + (c0 + 1)];
            double h01 = heights[(r0 + 1) * res + c0];
            double h11 = heights[(r0 + 1) * res + (c0 + 1)];

            double h0 = h00 * (1.0 - tx) + h10 * tx;
            double h1 = h01 * (1.0 - tx) + h11 * tx;
            return h0 * (1.0 - tz) + h1 * tz;
        }

        public double sampleLocalY(double x, double z, double verticalExaggeration) {
            return (sampleElevation(x, z) - BASE_ELEVATION) * verticalExaggeration;
        }
    }

    private static final class TileData {
        final int tx, ty;
        final BufferedImage img;

        TileData(int tx, int ty, BufferedImage img) {
            this.tx = tx;
            this.ty = ty;
            this.img = img;
        }
    }

    public static TerrainModel loadTerrain(Path cacheDir, ExecutorService pool, SpatialWaterGrid waterGrid) {
        double half = TERRAIN_SIZE_M * 0.5;
        double minLon = GeoProjection.localXToLon(-half);
        double maxLon = GeoProjection.localXToLon(half);
        double minLat = GeoProjection.localZToLat(half);
        double maxLat = GeoProjection.localZToLat(-half);

        int txMin = GeoProjection.lonToTileX(minLon, DEM_ZOOM);
        int txMax = GeoProjection.lonToTileX(maxLon, DEM_ZOOM);
        int tyMin = GeoProjection.latToTileY(maxLat, DEM_ZOOM);
        int tyMax = GeoProjection.latToTileY(minLat, DEM_ZOOM);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .build();

        List<CompletableFuture<TileData>> futures = new ArrayList<>();
        for (int tx = txMin; tx <= txMax; tx++) {
            for (int ty = tyMin; ty <= tyMax; ty++) {
                final int ftx = tx;
                final int fty = ty;
                futures.add(CompletableFuture.supplyAsync(
                        () -> fetchTile(client, cacheDir, DEM_ZOOM, ftx, fty), pool));
            }
        }

        List<TileData> loadedTiles = new ArrayList<>();
        for (CompletableFuture<TileData> f : futures) {
            TileData td = f.join();
            if (td != null && td.img != null) {
                loadedTiles.add(td);
            }
        }

        boolean hasRealDem = !loadedTiles.isEmpty();
        float[] heights = new float[GRID_RES * GRID_RES];
        boolean[] carvedRiver = new boolean[GRID_RES * GRID_RES];

        for (int r = 0; r < GRID_RES; r++) {
            double z = -half + (r / (double) (GRID_RES - 1)) * TERRAIN_SIZE_M;
            double lat = GeoProjection.localZToLat(z);
            for (int c = 0; c < GRID_RES; c++) {
                double x = -half + (c / (double) (GRID_RES - 1)) * TERRAIN_SIZE_M;
                double lon = GeoProjection.localXToLon(x);

                double elev = hasRealDem
                        ? sampleTerrariumTiles(loadedTiles, lon, lat)
                        : analyticalLendakElevation(x, z);

                SpatialWaterGrid.WaterHit wh = waterGrid.queryNearest(x, z);
                if (wh != null && wh.distanceToCenter < wh.halfWidth + 5.0) {
                    double t = Math.max(0.0, Math.min(1.0, (wh.distanceToCenter - wh.halfWidth * 0.4) / (wh.halfWidth + 5.0)));
                    double carve = (1.0 - t * t) * 1.55;
                    elev -= carve;
                    if (wh.distanceToCenter <= wh.halfWidth * 1.15) {
                        carvedRiver[r * GRID_RES + c] = true;
                    }
                }
                heights[r * GRID_RES + c] = (float) elev;
            }
        }

        return new TerrainModel(GRID_RES, TERRAIN_SIZE_M, heights, carvedRiver, hasRealDem);
    }

    private static TileData fetchTile(HttpClient client, Path cacheDir, int z, int x, int y) {
        Path file = cacheDir.resolve(String.format("dem_%d_%d_%d.png", z, x, y));
        try {
            if (Files.exists(file) && Files.size(file) > 100) {
                BufferedImage img = ImageIO.read(file.toFile());
                if (img != null) return new TileData(x, y, img);
            }
            String url = String.format(TERRARIUM_URL, z, x, y);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "Lendak3DGeodesy/1.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200 && resp.body().length > 100) {
                Files.write(file, resp.body());
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(resp.body()));
                if (img != null) return new TileData(x, y, img);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static double sampleTerrariumTiles(List<TileData> tiles, double lon, double lat) {
        double exactX = (lon + 180.0) / 360.0 * (1 << DEM_ZOOM);
        double rad = Math.toRadians(lat);
        double exactY = (1.0 - Math.log(Math.tan(rad) + 1.0 / Math.cos(rad)) / Math.PI) / 2.0 * (1 << DEM_ZOOM);

        int tx = (int) Math.floor(exactX);
        int ty = (int) Math.floor(exactY);

        for (TileData td : tiles) {
            if (td.tx == tx && td.ty == ty) {
                int w = td.img.getWidth();
                int h = td.img.getHeight();
                double px = (exactX - tx) * (w - 1);
                double py = (exactY - ty) * (h - 1);
                int x0 = Math.max(0, Math.min(w - 2, (int) Math.floor(px)));
                int y0 = Math.max(0, Math.min(h - 2, (int) Math.floor(py)));
                double fx = px - x0;
                double fy = py - y0;

                double e00 = decodeTerrariumPixel(td.img.getRGB(x0, y0));
                double e10 = decodeTerrariumPixel(td.img.getRGB(x0 + 1, y0));
                double e01 = decodeTerrariumPixel(td.img.getRGB(x0, y0 + 1));
                double e11 = decodeTerrariumPixel(td.img.getRGB(x0 + 1, y0 + 1));
                return (e00 * (1 - fx) + e10 * fx) * (1 - fy) + (e01 * (1 - fx) + e11 * fx) * fy;
            }
        }
        return 745.0;
    }

    private static double decodeTerrariumPixel(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        return (r * 256.0 + g + b / 256.0) - 32768.0;
    }

    public static double analyticalLendakElevation(double x, double z) {
        double nwSlope = (-x * 0.042) + (-z * 0.068);
        double base = 746.0 + nwSlope;

        double dxKicora = x + 1550.0;
        double dzKicora = z + 1450.0;
        double kicora = 245.0 * Math.exp(-(dxKicora * dxKicora + dzKicora * dzKicora) / (2.0 * 920.0 * 920.0));

        double dxTatry = x + 2850.0;
        double dzTatry = z + 950.0;
        double tatry = 580.0 * Math.exp(-(dxTatry * dxTatry + dzTatry * dzTatry) / (2.0 * 1350.0 * 1350.0));

        double valleyDip = -22.0 * Math.exp(-Math.pow((x * 0.55 + z * 0.83 - 1350.0) / 550.0, 2.0));
        double micro = 3.2 * Math.sin(x * 0.0045) * Math.cos(z * 0.0045);
        return Math.max(692.0, base + kicora + tatry + valleyDip + micro);
    }
}