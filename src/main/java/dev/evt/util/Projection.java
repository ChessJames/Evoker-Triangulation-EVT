package dev.evt.util;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/**
 * Projects world positions into gui-scaled screen space so nametags can be
 * drawn as flat HUD elements. 26.2's {@link Camera} exposes the frame's actual
 * view-rotation-projection matrix (bob and FOV effects included), so this is
 * pure math over public API — no mixins.
 */
public final class Projection {

    private Projection() {}

    /**
     * @return (screenX, screenY, -depth) in gui-scaled coordinates, or
     *         {@code null} when the point is behind the camera. Depth is the
     *         distance along the camera's forward axis, negated to match the
     *         camera-space Z convention (so pass {@code -result.z} as depth).
     */
    public static Vector3f worldToScreen(double x, double y, double z, Camera camera) {
        Minecraft mc = Minecraft.getInstance();
        Matrix4f viewProj = camera.getViewRotationProjectionMatrix(new Matrix4f());
        Vec3 camPos = camera.position();

        Vector4f v = new Vector4f((float) (x - camPos.x), (float) (y - camPos.y), (float) (z - camPos.z), 1f);
        viewProj.transform(v);
        if (v.w <= 1.0e-5f) return null; // behind camera

        float ndcX = v.x / v.w;
        float ndcY = v.y / v.w;
        int guiW = mc.getWindow().getGuiScaledWidth();
        int guiH = mc.getWindow().getGuiScaledHeight();

        // Clip-space w equals the camera-space depth for a perspective projection.
        return new Vector3f((1.0f + ndcX) * 0.5f * guiW, (1.0f - ndcY) * 0.5f * guiH, -v.w);
    }

    /**
     * GUI-space scale matching vanilla's 0.025-world-unit nameplate size after
     * perspective projection, floored at {@code minScale}.
     *
     * @param depth positive distance along the camera forward axis ({@code -screen.z})
     */
    public static float nameplateScale(float depth, float minScale) {
        Minecraft mc = Minecraft.getInstance();
        float fov = mc.gameRenderer.mainCamera().getFov();
        float tanHalf = (float) Math.tan(Math.toRadians(fov * 0.5));
        int guiH = mc.getWindow().getGuiScaledHeight();
        float scale = 0.025f * guiH / (2.0f * Math.max(depth, 0.1f) * tanHalf);
        return Math.max(scale, minScale);
    }
}
