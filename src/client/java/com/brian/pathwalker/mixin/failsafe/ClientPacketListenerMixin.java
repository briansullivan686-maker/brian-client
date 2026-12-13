package com.brian.pathwalker.mixin.failsafe;

import com.brian.pathwalker.module.impl.FailsafesModule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Failsafes: what the server does to the player, as it arrives. Each handler first runs on the network thread, where it
 * only hands itself to the game thread; these hooks look only on the game thread (so once per packet), before and after
 * the packet is applied.
 */
@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {
	private static boolean pathwalker$gameThread() {
		return Minecraft.getInstance().isSameThread();
	}

	@Inject(method = "handleMovePlayer", at = @At("HEAD"))
	private void pathwalker$beforeTeleport(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.before();
	}

	@Inject(method = "handleMovePlayer", at = @At("TAIL"))
	private void pathwalker$afterTeleport(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.afterTeleport();
	}

	@Inject(method = "handleRotatePlayer", at = @At("HEAD"))
	private void pathwalker$beforeRotation(ClientboundPlayerRotationPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.before();
	}

	@Inject(method = "handleRotatePlayer", at = @At("TAIL"))
	private void pathwalker$afterRotation(ClientboundPlayerRotationPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.afterRotation();
	}

	@Inject(method = "handleSetEntityMotion", at = @At("HEAD"))
	private void pathwalker$motion(ClientboundSetEntityMotionPacket packet, CallbackInfo ci) {
		Minecraft mc = Minecraft.getInstance();
		if (!pathwalker$gameThread() || mc.player == null || packet.id() != mc.player.getId()) return;
		Vec3 v = packet.movement();
		FailsafesModule.motion(v.x, v.y, v.z);
	}

	@Inject(method = "handleExplosion", at = @At("HEAD"))
	private void pathwalker$explosion(ClientboundExplodePacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) packet.playerKnockback().ifPresent(v -> FailsafesModule.explosion(v.x, v.y, v.z));
	}

	@Inject(method = "handleSetHeldSlot", at = @At("HEAD"))
	private void pathwalker$beforeHeldSlot(ClientboundSetHeldSlotPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.before();
	}

	@Inject(method = "handleSetHeldSlot", at = @At("TAIL"))
	private void pathwalker$afterHeldSlot(ClientboundSetHeldSlotPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.afterHeldSlot();
	}

	@Inject(method = "handleOpenScreen", at = @At("HEAD"))
	private void pathwalker$screen(ClientboundOpenScreenPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.screenOpened(packet.getTitle().getString());
	}

	@Inject(method = "handleRespawn", at = @At("TAIL"))
	private void pathwalker$respawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
		if (pathwalker$gameThread()) FailsafesModule.worldChanged();
	}
}
