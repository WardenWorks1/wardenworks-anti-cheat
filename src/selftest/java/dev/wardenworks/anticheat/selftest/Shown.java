package dev.wardenworks.anticheat.selftest;

import java.util.Random;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** One entity exactly where a vanilla client shows it: it slides to each spot over 3 ticks, and gets its pose with lag. */
final class Shown {
	private final Entity e;
	private final VecDeltaCodec codec = new VecDeltaCodec();
	private Pose pose = Pose.STANDING;
	/** InterpolationHandler. */
	private Vec3 to = Vec3.ZERO;
	private int steps;
	@Nullable Vec3 at;

	/** Watches the bot's packets. Call {@link #tick} at the end of its script every tick (entities tick after the keys). */
	Shown(Bot b, Entity e) {
		this.e = e;
		var next = b.cheats.onPacket;
		b.cheats.onPacket = (bb, p) -> {
			packet(p);
			if (next != null) next.accept(bb, p);
		};
	}

	private void packet(Packet<?> p) {
		if (p instanceof ClientboundAddEntityPacket a && a.getId() == e.getId()) {
			at = to = new Vec3(a.getX(), a.getY(), a.getZ());
			codec.setBase(at);
			steps = 0;
		} else if (p instanceof ClientboundMoveEntityPacket m && dev.wardenworks.anticheat.platform.Priv.entityId(m) == e.getId()) {
			if (m.hasPosition()) {
				to = codec.decode(m.getXa(), m.getYa(), m.getZa());
				codec.setBase(to);
			} else if (steps == 0) to = at;
			// a turn starts the slide over too
			steps = 3;
		} else if (p instanceof ClientboundEntityPositionSyncPacket s && s.id() == e.getId()) {
			to = s.values().position();
			codec.setBase(to);
			steps = 3;
		} else if (p instanceof ClientboundSetEntityDataPacket d && d.id() == e.getId()) {
			for (var v : d.packedItems()) if (v.value() instanceof Pose q) pose = q;
		}
	}

	void tick() {
		if (steps <= 0 || at == null) return;
		double d = 1.0 / steps--;
		at = new Vec3(Mth.lerp(d, at.x, to.x), Mth.lerp(d, at.y, to.y), Mth.lerp(d, at.z, to.z));
	}

	@Nullable AABB box() {
		return at == null ? null : e.getDimensions(pose).makeBoundingBox(at);
	}

	/** Looks at a random spot on this box, mostly right at its edges. False if that spot is out of reach. */
	static boolean aim(Bot b, AABB box, Random rnd, double reach) {
		Vec3 eye = b.eye();
		double[] f = new double[3];
		for (int i = 0; i < 3; i++) f[i] = rnd.nextInt(4) > 0 ? rnd.nextInt(2) : rnd.nextDouble();
		AABB in = box.deflate(1e-4);
		Vec3 spot = new Vec3(Mth.lerp(f[0], in.minX, in.maxX), Mth.lerp(f[1], in.minY, in.maxY), Mth.lerp(f[2], in.minZ, in.maxZ));
		b.lookAt(spot);
		var hit = box.clip(eye, eye.add(b.look().scale(reach)));
		return hit.isPresent();
	}
}
