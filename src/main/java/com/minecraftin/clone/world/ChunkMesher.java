package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import com.minecraftin.clone.engine.TextureAtlas;
import com.minecraftin.clone.util.FloatArrayBuilder;

// This class converts a chunk snapshot into vertices positioned relative to the chunk.
// The order of vertex data must match WorldRenderer and the world.vert shader.
public final class ChunkMesher {

    // Each vertex stores XYZ position, UV texture coordinates, shade, sky light, and block light.
    public static final int STRIDE_FLOATS = 8;

    // Cache enum values to avoid allocating the same face array for every build.
    private static final Face[] FACES = Face.values();

    // Ambient occlusion (AO) darkens corners surrounded by full, opaque cubes.
    // A corner blocked on both sides gets the darkest shade.
    private static final float[] AO_LEVELS = { 0.55f, 0.70f, 0.85f, 1.0f };

    // Each row stores the XYZ coordinates of four corners in the order used for drawing.
    // The rows follow the Face enum order of north, south, west, east, up, and down.
    private static final int[][] FACE_POSITIONS = {
            { 1, 0, 0, 0, 0, 0, 0, 1, 0, 1, 1, 0 },
            { 0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1, 1 },
            { 0, 0, 0, 0, 0, 1, 0, 1, 1, 0, 1, 0 },
            { 1, 0, 1, 1, 0, 0, 1, 1, 0, 1, 1, 1 },
            { 0, 1, 0, 1, 1, 0, 1, 1, 1, 0, 1, 1 },
            { 0, 0, 0, 0, 0, 1, 1, 0, 1, 1, 0, 0 },
    };

    // Two axes along each face point toward the cells used to shade its corners.
    private static final int[][] FACE_TANGENT1 = {
            { 1, 0, 0 }, { 1, 0, 0 }, { 0, 0, 1 }, { 0, 0, 1 }, { 1, 0, 0 }, { 1, 0, 0 },
    };
    private static final int[][] FACE_TANGENT2 = {
            { 0, 1, 0 }, { 0, 1, 0 }, { 0, 1, 0 }, { 0, 1, 0 }, { 0, 0, 1 }, { 0, 0, 1 },
    };

    // These signs select the step direction along each axis for each corner in FACE_POSITIONS.
    private static final int[][] FACE_SU = {
            { 1, -1, -1, 1 },
            { -1, 1, 1, -1 },
            { -1, 1, 1, -1 },
            { 1, -1, -1, 1 },
            { -1, 1, 1, -1 },
            { -1, -1, 1, 1 },
    };
    private static final int[][] FACE_SV = {
            { -1, -1, 1, 1 },
            { -1, -1, 1, 1 },
            { -1, -1, 1, 1 },
            { -1, -1, 1, 1 },
            { -1, -1, 1, 1 },
            { -1, 1, 1, -1 },
    };

    // Store both ways to split a face into triangles so the mesh can reuse the same corner indices.
    private static final int[] QUAD_ORDER_NORMAL = { 0, 1, 2, 2, 3, 0 };
    private static final int[] QUAD_ORDER_FLIPPED = { 1, 2, 3, 3, 0, 1 };

    // Separate the vertices so the renderer can draw opaque faces before blending glass and water.
    public record MeshData(float[] opaqueVertices, float[] translucentVertices) {
    }

    private ChunkMesher() {
    }

    // Skip hidden faces of full cubes, but keep all faces of smaller shapes.
    // Check for cancellation before building each horizontal layer.
    public static MeshData build(ChunkSnapshot chunk) {
        FloatArrayBuilder opaqueVertices = new FloatArrayBuilder(16384);
        FloatArrayBuilder translucentVertices = new FloatArrayBuilder(4096);
        ChunkSnapshot sampler = chunk;

        // Each build gets its own temporary arrays so workers can build different chunks at once.
        FaceScratch scratch = new FaceScratch();

        for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("Chunk meshing interrupted");
            }
            for (int z = 0; z < GameConfig.CHUNK_SIZE; z++) {
                for (int x = 0; x < GameConfig.CHUNK_SIZE; x++) {
                    BlockType block = chunk.get(x, y, z);

                    if (block == BlockType.AIR) {
                        continue;
                    }

                    FloatArrayBuilder targetVertices = block.isTranslucent() ? translucentVertices : opaqueVertices;

                    if (!block.isFullCube()) {
                        // Keep all faces to avoid holes in thin shapes and stairs.
                        addBlockBoxes(targetVertices, sampler, block, x, y, z);
                        continue;
                    }

                    for (Face face : FACES) {
                        int neighborX = x + face.dx();
                        int neighborY = y + face.dy();
                        int neighborZ = z + face.dz();
                        // The snapshot border lets workers read neighbors without loading chunks.
                        BlockType neighbor = chunk.get(neighborX, neighborY, neighborZ);

                        if (!shouldRenderFace(block, neighbor)) {
                            continue;
                        }

                        int tile = block.tileForFace(face);
                        float u0 = TextureAtlas.u0(tile);
                        float v0 = TextureAtlas.v0(tile);
                        float u1 = TextureAtlas.u1(tile);
                        float v1 = TextureAtlas.v1(tile);

                        addFace(targetVertices, sampler, x, y, z, face, u0, v0, u1, v1, scratch);
                    }
                }
            }
        }

        return new MeshData(opaqueVertices.toArray(), translucentVertices.toArray());
    }

    // A full cube needs a face wherever the adjacent block could leave that face visible.
    private static boolean shouldRenderFace(BlockType current, BlockType neighbor) {
        if (neighbor == BlockType.AIR) {
            return true;
        }

        // Hide faces between any two water strengths and against opaque full cubes.
        if (current.isWaterBlock()) {
            return !neighbor.isWaterBlock() && (!neighbor.isFullCube() || neighbor.isTransparent());
        }

        // Keep the face beside partial blocks because their geometry may leave it exposed.
        if (!neighbor.isFullCube()) {
            return true;
        }

        // Hide the shared face between identical transparent full cubes.
        if (current.isTransparent() && neighbor == current) {
            return false;
        }

        return neighbor.isTransparent();
    }

    // Shade each corner of a full cube using nearby light samples and ambient occlusion.
    private static void addFace(
            FloatArrayBuilder out,
            ChunkSnapshot sampler,
            int x,
            int y,
            int z,
            Face face,
            float u0,
            float v0,
            float u1,
            float v1,
            FaceScratch scratch) {
        int faceIndex = face.ordinal();
        int[] positions = FACE_POSITIONS[faceIndex];
        int[] t1 = FACE_TANGENT1[faceIndex];
        int[] t2 = FACE_TANGENT2[faceIndex];
        int[] suList = FACE_SU[faceIndex];
        int[] svList = FACE_SV[faceIndex];

        // Use the cell immediately outside the face as the base light sample.
        int baseX = x + face.dx();
        int baseY = y + face.dy();
        int baseZ = z + face.dz();
        float faceShade = face.light();

        float[] shade = scratch.shade;
        float[] sky = scratch.sky;
        float[] blockLight = scratch.blockLight;
        int baseSky = sampler.sky(baseX, baseY, baseZ);
        int baseBlock = sampler.block(baseX, baseY, baseZ);

        for (int i = 0; i < 4; i++) {
            int su = suList[i];
            int sv = svList[i];
            int o1x = t1[0] * su;
            int o1y = t1[1] * su;
            int o1z = t1[2] * su;
            int o2x = t2[0] * sv;
            int o2y = t2[1] * sv;
            int o2z = t2[2] * sv;

            boolean side1 = sampler.occludes(baseX + o1x, baseY + o1y, baseZ + o1z);
            boolean side2 = sampler.occludes(baseX + o2x, baseY + o2y, baseZ + o2z);
            boolean corner = sampler.occludes(baseX + o1x + o2x, baseY + o1y + o2y, baseZ + o1z + o2z);

            int ao = (side1 && side2) ? 0 : 3 - ((side1 ? 1 : 0) + (side2 ? 1 : 0) + (corner ? 1 : 0));
            shade[i] = faceShade * AO_LEVELS[ao];

            // Average the light in four cells around each corner.
            // Use the base sample for blocked cells to avoid darkening the corner twice.
            int sumSky = baseSky;
            int sumBlock = baseBlock;

            sumSky += side1 ? baseSky : sampler.sky(baseX + o1x, baseY + o1y, baseZ + o1z);
            sumBlock += side1 ? baseBlock : sampler.block(baseX + o1x, baseY + o1y, baseZ + o1z);
            sumSky += side2 ? baseSky : sampler.sky(baseX + o2x, baseY + o2y, baseZ + o2z);
            sumBlock += side2 ? baseBlock : sampler.block(baseX + o2x, baseY + o2y, baseZ + o2z);
            sumSky += corner ? baseSky : sampler.sky(baseX + o1x + o2x, baseY + o1y + o2y, baseZ + o1z + o2z);
            sumBlock += corner ? baseBlock : sampler.block(baseX + o1x + o2x, baseY + o1y + o2y, baseZ + o1z + o2z);

            sky[i] = sumSky / (4.0f * LightEngine.MAX_LIGHT);
            blockLight[i] = sumBlock / (4.0f * LightEngine.MAX_LIGHT);
        }

        // Map the corners to the bottom left, bottom right, top right, and top left of the texture.
        float[] px = scratch.px;
        float[] py = scratch.py;
        float[] pz = scratch.pz;
        for (int i = 0; i < 4; i++) {
            px[i] = x + positions[i * 3];
            py[i] = y + positions[i * 3 + 1];
            pz[i] = z + positions[i * 3 + 2];
        }
        float[] u = scratch.u;
        float[] v = scratch.v;
        u[0] = u0;
        u[1] = u1;
        u[2] = u1;
        u[3] = u0;
        v[0] = v1;
        v[1] = v1;
        v[2] = v0;
        v[3] = v0;

        // Use the brighter diagonal to reduce visible shading lines across the face.
        boolean flip = shade[0] + shade[2] < shade[1] + shade[3];
        int[] order = flip ? QUAD_ORDER_FLIPPED : QUAD_ORDER_NORMAL;

        for (int index : order) {
            out.add(px[index], py[index], pz[index], u[index], v[index],
                    shade[index], sky[index], blockLight[index]);
        }
    }

    // Draw all boxes that form a partial block, such as the two steps of a stair.
    private static void addBlockBoxes(FloatArrayBuilder out, ChunkSnapshot sampler, BlockType block, int x, int y,
            int z) {
        // Use the block's own light levels for every corner so a torch lights its own shape.
        float skyLight = sampler.sky(x, y, z) / (float) LightEngine.MAX_LIGHT;
        float blockLight = sampler.block(x, y, z) / (float) LightEngine.MAX_LIGHT;

        for (BlockBounds bounds : block.renderBoxes()) {
            addBox(out, block, x, y, z, bounds, skyLight, blockLight);
        }
    }

    // Move the box into chunk coordinates and crop the texture to match its portion of the block.
    // Keep the crop aligned with the corner order in addBoxFace().
    private static void addBox(FloatArrayBuilder out, BlockType block, float x, float y, float z,
            BlockBounds bounds, float skyLight, float blockLight) {
        float minX = x + bounds.minX();
        float minY = y + bounds.minY();
        float minZ = z + bounds.minZ();
        float maxX = x + bounds.maxX();
        float maxY = y + bounds.maxY();
        float maxZ = z + bounds.maxZ();

        // Limit texture coordinates to this tile even when a fence post extends above its cell.
        float x0f = clamp01(bounds.minX());
        float y0f = clamp01(bounds.minY());
        float z0f = clamp01(bounds.minZ());
        float x1f = clamp01(bounds.maxX());
        float y1f = clamp01(bounds.maxY());
        float z1f = clamp01(bounds.maxZ());

        for (Face face : FACES) {
            int tile = block.tileForFace(face);
            float u0 = TextureAtlas.u0(tile);
            float v0 = TextureAtlas.v0(tile);
            float uSpan = TextureAtlas.u1(tile) - u0;
            float vSpan = TextureAtlas.v1(tile) - v0;

            // Flip the vertical coordinate because texture rows run down while block height increases upward.
            float sideV0 = v0 + (1.0f - y1f) * vSpan;
            float sideV1 = v0 + (1.0f - y0f) * vSpan;

            float subU0;
            float subU1;
            float subV0;
            float subV1;
            switch (face) {
                case NORTH -> {
                    subU0 = u0 + (1.0f - x1f) * uSpan;
                    subU1 = u0 + (1.0f - x0f) * uSpan;
                    subV0 = sideV0;
                    subV1 = sideV1;
                }
                case SOUTH -> {
                    subU0 = u0 + x0f * uSpan;
                    subU1 = u0 + x1f * uSpan;
                    subV0 = sideV0;
                    subV1 = sideV1;
                }
                case WEST -> {
                    subU0 = u0 + z0f * uSpan;
                    subU1 = u0 + z1f * uSpan;
                    subV0 = sideV0;
                    subV1 = sideV1;
                }
                case EAST -> {
                    subU0 = u0 + (1.0f - z1f) * uSpan;
                    subU1 = u0 + (1.0f - z0f) * uSpan;
                    subV0 = sideV0;
                    subV1 = sideV1;
                }
                case UP -> {
                    subU0 = u0 + x0f * uSpan;
                    subU1 = u0 + x1f * uSpan;
                    subV0 = v0 + (1.0f - z1f) * vSpan;
                    subV1 = v0 + (1.0f - z0f) * vSpan;
                }
                default -> {
                    subU0 = u0 + z0f * uSpan;
                    subU1 = u0 + z1f * uSpan;
                    subV0 = v0 + (1.0f - x1f) * vSpan;
                    subV1 = v0 + (1.0f - x0f) * vSpan;
                }
            }

            addBoxFace(out, face, minX, minY, minZ, maxX, maxY, maxZ, subU0, subV0, subU1, subV1,
                    face.light(), skyLight, blockLight);
        }
    }

    private static float clamp01(float value) {
        return Math.min(1.0f, Math.max(0.0f, value));
    }

    // Use the same vertex layout as full-cube faces, with corners taken from the render box.
    private static void addBoxFace(
            FloatArrayBuilder out,
            Face face,
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ,
            float u0,
            float v0,
            float u1,
            float v1,
            float shade,
            float skyLight,
            float blockLight) {
        switch (face) {
            case NORTH -> addQuad(out, maxX, minY, minZ, minX, minY, minZ, minX, maxY, minZ, maxX, maxY, minZ,
                    u0, v0, u1, v1, shade, skyLight, blockLight);
            case SOUTH -> addQuad(out, minX, minY, maxZ, maxX, minY, maxZ, maxX, maxY, maxZ, minX, maxY, maxZ,
                    u0, v0, u1, v1, shade, skyLight, blockLight);
            case WEST -> addQuad(out, minX, minY, minZ, minX, minY, maxZ, minX, maxY, maxZ, minX, maxY, minZ,
                    u0, v0, u1, v1, shade, skyLight, blockLight);
            case EAST -> addQuad(out, maxX, minY, maxZ, maxX, minY, minZ, maxX, maxY, minZ, maxX, maxY, maxZ,
                    u0, v0, u1, v1, shade, skyLight, blockLight);
            case UP -> addQuad(out, minX, maxY, minZ, maxX, maxY, minZ, maxX, maxY, maxZ, minX, maxY, maxZ,
                    u0, v0, u1, v1, shade, skyLight, blockLight);
            case DOWN -> addQuad(out, minX, minY, minZ, minX, minY, maxZ, maxX, minY, maxZ, maxX, minY, minZ,
                    u0, v0, u1, v1, shade, skyLight, blockLight);
        }
    }

    // Split the rectangle into two triangles that share the diagonal from corner A to corner C.
    private static void addQuad(
            FloatArrayBuilder out,
            float ax, float ay, float az,
            float bx, float by, float bz,
            float cx, float cy, float cz,
            float dx, float dy, float dz,
            float u0, float v0, float u1, float v1,
            float shade, float skyLight, float blockLight) {
        out.add(ax, ay, az, u0, v1, shade, skyLight, blockLight);
        out.add(bx, by, bz, u1, v1, shade, skyLight, blockLight);
        out.add(cx, cy, cz, u1, v0, shade, skyLight, blockLight);

        out.add(cx, cy, cz, u1, v0, shade, skyLight, blockLight);
        out.add(dx, dy, dz, u0, v0, shade, skyLight, blockLight);
        out.add(ax, ay, az, u0, v1, shade, skyLight, blockLight);
    }

    // One set of arrays holds the four corners of the current face and is reused throughout the build.
    private static final class FaceScratch {
        private final float[] shade = new float[4];
        private final float[] sky = new float[4];
        private final float[] blockLight = new float[4];
        private final float[] px = new float[4];
        private final float[] py = new float[4];
        private final float[] pz = new float[4];
        private final float[] u = new float[4];
        private final float[] v = new float[4];
    }

}
