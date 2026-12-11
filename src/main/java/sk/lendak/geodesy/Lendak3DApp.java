package sk.lendak.geodesy;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.lwjgl.glfw.Callbacks.glfwFreeCallbacks;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * Hlavna desktopova 3D geodeticka aplikacia pre obec Lendak (LWJGL 3 / OpenGL 3.3 Core).
 * Vsetky DEM vyskove dlazdice aj OSM vektory sa nacitavaju paralelne na pozadi bez zamrznutia UI.
 */
public final class Lendak3DApp {

    private enum NavMode {
        STREET_VIEW("Street View (1.75 m)"),
        FREE_WALK("Chodza FPS (1.75 m)"),
        DRONE_3D("Dron / Orto 3D");

        final String label;
        NavMode(String label) { this.label = label; }
    }

    private long window;
    private int width = 1440;
    private int height = 900;

    private final Vector3f camPos = new Vector3f(0.0f, 55.0f, 160.0f);
    private float yaw = -90.0f;
    private float pitch = -14.0f;
    private boolean cursorLocked = false;
    private double lastMouseX, lastMouseY;
    private boolean firstMouse = true;

    private NavMode navMode = NavMode.DRONE_3D;
    private boolean showContours = true;
    private boolean zoningMode = false;
    private boolean wireframe = false;
    private float verticalScale = 1.0f;
    private int teleportIdx = 0;

    private volatile DemTerrainLoader.TerrainModel terrainModel;
    private volatile OsmOverpassLoader.OsmDataset osmDataset;
    private volatile MeshBuilder.BuiltSceneBuffers pendingBuffers;
    private volatile String loadingStatus = "Inicializujem geodeticke vlakna (DEM + OSM Overpass)...";

    private GpuMesh terrainMesh;
    private GpuMesh buildingMesh;
    private GpuMesh roadsWaterMesh;
    private GpuMesh forestMesh;

    private static final double[][] TELEPORT_POINTS = {
            {0.0, 20.0, 45.0, -90.0, -15.0},
            {-320.0, 260.0, 35.0, -45.0, -14.0},
            {420.0, -290.0, 35.0, -135.0, -14.0},
            {820.0, 1120.0, 45.0, -140.0, -16.0},
            {-1350.0, -1250.0, 90.0, 45.0, -20.0}
    };

    private static final String[] TELEPORT_NAMES = {
            "Centrum - Kostol sv. Mikulasa",
            "Hlavna ulica (juzna cast)",
            "Hlavna ulica (severna cast)",
            "Udolie rieky Biela",
            "Vyhliadka svah Kicora"
    };

    public static void main(String[] args) {
        new Lendak3DApp().run();
    }

    public void run() {
        initWindow();
        GL.createCapabilities();

        glEnable(GL_DEPTH_TEST);
        glEnable(GL_CULL_FACE);
        glCullFace(GL_BACK);

        ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "Lendak3D-GeoWorker");
            t.setDaemon(true);
            return t;
        });

        startBackgroundDataPipeline(pool);

        try (ShaderProgram shader = new ShaderProgram()) {
            loop(shader);
        } finally {
            if (terrainMesh != null) terrainMesh.close();
            if (buildingMesh != null) buildingMesh.close();
            if (roadsWaterMesh != null) roadsWaterMesh.close();
            if (forestMesh != null) forestMesh.close();
            pool.shutdownNow();
            glfwFreeCallbacks(window);
            glfwDestroyWindow(window);
            glfwTerminate();
            GLFWErrorCallback cb = glfwSetErrorCallback(null);
            if (cb != null) cb.free();
        }
    }

    private void startBackgroundDataPipeline(ExecutorService pool) {
        CompletableFuture.runAsync(() -> {
            try {
                Path cacheDir = Paths.get(System.getProperty("user.home"), ".lendak3d", "cache");
                Files.createDirectories(cacheDir);

                loadingStatus = "Stahujem OSM budovy, 30 ulic a vodne toky (Overpass API)...";
                OsmOverpassLoader.OsmDataset osm = OsmOverpassLoader.loadOsmData(cacheDir);
                this.osmDataset = osm;

                loadingStatus = "Nacitavam realny 3D DEM teren (7x7 km, AWS Terrarium) a koryta riek...";
                DemTerrainLoader.TerrainModel terrain = DemTerrainLoader.loadTerrain(cacheDir, pool, osm.waterGrid);
                this.terrainModel = terrain;

                loadingStatus = "Generujem 3D geometriu (" + osm.buildings.size() + " budov + DMR 5.0)...";
                MeshBuilder.BuiltSceneBuffers bufs = MeshBuilder.buildAllBuffers(terrain, osm);
                this.pendingBuffers = bufs;
                this.loadingStatus = null;
            } catch (Exception e) {
                e.printStackTrace();
                this.loadingStatus = "Chyba nacitania: " + e.getMessage();
            }
        }, pool);
    }

    private void initWindow() {
        GLFWErrorCallback.createPrint(System.err).set();
        if (!glfwInit()) {
            throw new IllegalStateException("Nepodarilo sa inicializovat GLFW.");
        }

        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        glfwWindowHint(GLFW_SAMPLES, 4);

        window = glfwCreateWindow(width, height, "3D Geodeticky model - Obec Lendak (Nacitavam...)", NULL, NULL);
        if (window == NULL) {
            throw new RuntimeException("Nepodarilo sa vytvorit GLFW okno.");
        }

        glfwSetFramebufferSizeCallback(window, (win, w, h) -> {
            this.width = Math.max(1, w);
            this.height = Math.max(1, h);
            glViewport(0, 0, this.width, this.height);
        });

        glfwSetMouseButtonCallback(window, (win, button, action, mods) -> {
            if (button == GLFW_MOUSE_BUTTON_LEFT && action == GLFW_PRESS && !cursorLocked) {
                setCursorLocked(true);
            }
        });

        glfwSetCursorPosCallback(window, (win, xpos, ypos) -> {
            if (!cursorLocked) return;
            if (firstMouse) {
                lastMouseX = xpos;
                lastMouseY = ypos;
                firstMouse = false;
            }
            float xoffset = (float) (xpos - lastMouseX) * 0.12f;
            float yoffset = (float) (lastMouseY - ypos) * 0.12f;
            lastMouseX = xpos;
            lastMouseY = ypos;

            yaw += xoffset;
            pitch = Math.max(-88.0f, Math.min(88.0f, pitch + yoffset));
        });

        glfwSetKeyCallback(window, (win, key, scancode, action, mods) -> {
            if (action != GLFW_PRESS) return;
            if (key == GLFW_KEY_ESCAPE || key == GLFW_KEY_TAB) {
                setCursorLocked(!cursorLocked);
            } else if (key == GLFW_KEY_1) {
                navMode = NavMode.STREET_VIEW;
                snapToNearestStreetNode();
            } else if (key == GLFW_KEY_2) {
                navMode = NavMode.FREE_WALK;
            } else if (key == GLFW_KEY_3) {
                navMode = NavMode.DRONE_3D;
                camPos.y += 28.0f;
            } else if (key == GLFW_KEY_F1) {
                showContours = !showContours;
            } else if (key == GLFW_KEY_F2) {
                zoningMode = !zoningMode;
            } else if (key == GLFW_KEY_F3) {
                wireframe = !wireframe;
                glPolygonMode(GL_FRONT_AND_BACK, wireframe ? GL_LINE : GL_FILL);
            } else if (key == GLFW_KEY_F4) {
                verticalScale = (verticalScale < 1.2f) ? 1.35f : 1.0f;
            } else if (key == GLFW_KEY_T) {
                teleportToNextLandmark();
            }
        });

        glfwMakeContextCurrent(window);
        glfwSwapInterval(1);
    }

    private void setCursorLocked(boolean locked) {
        this.cursorLocked = locked;
        this.firstMouse = true;
        glfwSetInputMode(window, GLFW_CURSOR, locked ? GLFW_CURSOR_DISABLED : GLFW_CURSOR_NORMAL);
    }

    private void snapToNearestStreetNode() {
        OsmOverpassLoader.OsmDataset osm = this.osmDataset;
        if (osm == null || osm.streetViewNodes.isEmpty()) return;
        double bestDistSq = Double.MAX_VALUE;
        double[] best = null;
        for (double[] node : osm.streetViewNodes) {
            double dx = node[0] - camPos.x;
            double dz = node[1] - camPos.z;
            double dSq = dx * dx + dz * dz;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = node;
            }
        }
        if (best != null) {
            camPos.x = (float) best[0];
            camPos.z = (float) best[1];
        }
    }

    private void teleportToNextLandmark() {
        double[] pt = TELEPORT_POINTS[teleportIdx];
        camPos.x = (float) pt[0];
        camPos.z = (float) pt[1];
        float groundY = (terrainModel != null)
                ? (float) terrainModel.sampleLocalY(pt[0], pt[1], verticalScale)
                : 15.0f;
        camPos.y = groundY + (float) pt[2];
        yaw = (float) pt[3];
        pitch = (float) pt[4];
        System.out.println("Teleport: " + TELEPORT_NAMES[teleportIdx]);
        teleportIdx = (teleportIdx + 1) % TELEPORT_POINTS.length;
    }

    private void loop(ShaderProgram shader) {
        double lastTime = glfwGetTime();
        double lastTitleUpdate = 0.0;
        int frames = 0;
        int currentFps = 0;

        Vector3f sunDir = new Vector3f(0.48f, 0.76f, 0.42f).normalize();

        while (!glfwWindowShouldClose(window)) {
            double now = glfwGetTime();
            float dt = (float) Math.min(0.05, now - lastTime);
            lastTime = now;
            frames++;

            MeshBuilder.BuiltSceneBuffers ready = this.pendingBuffers;
            if (ready != null) {
                this.pendingBuffers = null;
                if (terrainMesh != null) terrainMesh.close();
                if (buildingMesh != null) buildingMesh.close();
                if (roadsWaterMesh != null) roadsWaterMesh.close();
                if (forestMesh != null) forestMesh.close();

                terrainMesh = new GpuMesh(ready.terrainVerts);
                buildingMesh = new GpuMesh(ready.buildingVerts);
                roadsWaterMesh = new GpuMesh(ready.roadsAndWaterVerts);
                forestMesh = new GpuMesh(ready.treesVerts);

                if (terrainModel != null) {
                    camPos.y = (float) terrainModel.sampleLocalY(camPos.x, camPos.z, verticalScale) + 65.0f;
                }
            }

            updateCamera(dt);

            glClearColor(0.67f, 0.80f, 0.93f, 1.0f);
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

            if (terrainMesh != null) {
                Matrix4f proj = new Matrix4f().perspective(
                        (float) Math.toRadians(60.0), (float) width / height, 0.4f, 12000.0f);
                Vector3f front = getCameraFront();
                Matrix4f view = new Matrix4f().lookAt(camPos, new Vector3f(camPos).add(front), new Vector3f(0, 1, 0));
                Matrix4f projView = proj.mul(view);

                shader.bind();
                shader.setUniformMat4("uProjView", projView);
                shader.setUniformFloat("uVertScale", verticalScale);
                shader.setUniformVec3("uCamPos", camPos);
                shader.setUniformVec3("uSunDir", sunDir);
                shader.setUniformInt("uShowContours", showContours ? 1 : 0);
                shader.setUniformInt("uZoningMode", zoningMode ? 1 : 0);

                terrainMesh.draw();
                if (roadsWaterMesh != null) roadsWaterMesh.draw();
                if (buildingMesh != null) buildingMesh.draw();
                if (forestMesh != null) forestMesh.draw();
            }

            if (now - lastTitleUpdate >= 0.35) {
                currentFps = (int) Math.round(frames / (now - lastTitleUpdate));
                frames = 0;
                lastTitleUpdate = now;
                updateWindowHudTitle(currentFps);
            }

            glfwSwapBuffers(window);
            glfwPollEvents();
        }
    }

    private void updateCamera(float dt) {
        Vector3f front = getCameraFront();
        Vector3f flatFront = new Vector3f(front.x, 0.0f, front.z);
        if (flatFront.lengthSquared() > 1e-6f) flatFront.normalize();
        Vector3f right = new Vector3f(flatFront).cross(new Vector3f(0, 1, 0)).normalize();

        boolean fast = glfwGetKey(window, GLFW_KEY_LEFT_SHIFT) == GLFW_PRESS;
        float speed = (navMode == NavMode.DRONE_3D ? 110.0f : 14.0f) * (fast ? 3.2f : 1.0f);

        Vector3f moveDir = (navMode == NavMode.DRONE_3D) ? front : flatFront;

        if (glfwGetKey(window, GLFW_KEY_W) == GLFW_PRESS) camPos.fma(speed * dt, moveDir);
        if (glfwGetKey(window, GLFW_KEY_S) == GLFW_PRESS) camPos.fma(-speed * dt, moveDir);
        if (glfwGetKey(window, GLFW_KEY_A) == GLFW_PRESS) camPos.fma(-speed * dt, right);
        if (glfwGetKey(window, GLFW_KEY_D) == GLFW_PRESS) camPos.fma(speed * dt, right);

        if (navMode == NavMode.DRONE_3D) {
            if (glfwGetKey(window, GLFW_KEY_SPACE) == GLFW_PRESS) camPos.y += speed * dt * 0.8f;
            if (glfwGetKey(window, GLFW_KEY_C) == GLFW_PRESS) camPos.y -= speed * dt * 0.8f;
        }

        DemTerrainLoader.TerrainModel tm = this.terrainModel;
        if (tm != null) {
            float limit = (float) (tm.sizeMeters * 0.48);
            camPos.x = Math.max(-limit, Math.min(limit, camPos.x));
            camPos.z = Math.max(-limit, Math.min(limit, camPos.z));

            float groundY = (float) tm.sampleLocalY(camPos.x, camPos.z, verticalScale);
            if (navMode == NavMode.STREET_VIEW || navMode == NavMode.FREE_WALK) {
                camPos.y = groundY + 1.75f;
            } else {
                camPos.y = Math.max(groundY + 2.5f, camPos.y);
            }
        }
    }

    private Vector3f getCameraFront() {
        float radYaw = (float) Math.toRadians(yaw);
        float radPitch = (float) Math.toRadians(pitch);
        return new Vector3f(
                (float) (Math.cos(radYaw) * Math.cos(radPitch)),
                (float) Math.sin(radPitch),
                (float) (Math.sin(radYaw) * Math.cos(radPitch))
        ).normalize();
    }

    private void updateWindowHudTitle(int fps) {
        String status = this.loadingStatus;
        if (status != null) {
            glfwSetWindowTitle(window, "Lendak 3D Geodezia | " + status);
            return;
        }
        double sjtskY = GeoProjection.localToSjtskY(camPos.x, camPos.z);
        double sjtskX = GeoProjection.localToSjtskX(camPos.x, camPos.z);
        double elevBpv = (terrainModel != null)
                ? terrainModel.sampleElevation(camPos.x, camPos.z)
                : (DemTerrainLoader.BASE_ELEVATION + camPos.y);
        int bCount = (osmDataset != null) ? osmDataset.buildings.size() : 0;

        String title = String.format(
                "Lendak 3D [EPSG:5514] | %s | Y: %.1f m, X: %.1f m | Teren: %.2f m Bpv | Budovy: %d | %d FPS | [1-3] Rezim [F1-F4] Vrstvy [T] Teleport",
                navMode.label, sjtskY, sjtskX, elevBpv, bCount, fps
        );
        glfwSetWindowTitle(window, title);
    }
}