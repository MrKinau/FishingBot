/*
 * Created by David Luedtke (MrKinau)
 * 2019/10/18
 */

package systems.kinau.fishingbot.modules;

import com.google.common.primitives.Bytes;
import com.google.common.primitives.Ints;
import com.google.common.primitives.Longs;
import com.google.gson.JsonObject;
import lombok.Getter;
import org.apache.commons.codec.binary.Base32;
import systems.kinau.fishingbot.FishingBot;
import systems.kinau.fishingbot.event.EventHandler;
import systems.kinau.fishingbot.event.Listener;
import systems.kinau.fishingbot.event.configuration.CodeOfConductEvent;
import systems.kinau.fishingbot.event.configuration.ConfigurationFinishEvent;
import systems.kinau.fishingbot.event.configuration.ConfigurationStartEvent;
import systems.kinau.fishingbot.event.configuration.KnownPacksRequestedEvent;
import systems.kinau.fishingbot.event.login.EncryptionRequestEvent;
import systems.kinau.fishingbot.event.login.LoginDisconnectEvent;
import systems.kinau.fishingbot.event.login.LoginPluginRequestEvent;
import systems.kinau.fishingbot.event.login.LoginSuccessEvent;
import systems.kinau.fishingbot.event.login.SetCompressionEvent;
import systems.kinau.fishingbot.network.protocol.NetworkHandler;
import systems.kinau.fishingbot.network.protocol.Packet;
import systems.kinau.fishingbot.network.protocol.ProtocolConstants;
import systems.kinau.fishingbot.network.protocol.ProtocolState;
import systems.kinau.fishingbot.network.protocol.configuration.PacketOutCodeOfConduct;
import systems.kinau.fishingbot.network.protocol.configuration.PacketOutFinishConfiguration;
import systems.kinau.fishingbot.network.protocol.configuration.PacketOutKnownPacks;
import systems.kinau.fishingbot.network.protocol.configuration.PacketOutPluginMessage;
import systems.kinau.fishingbot.network.protocol.login.PacketOutEncryptionResponse;
import systems.kinau.fishingbot.network.protocol.login.PacketOutLoginAcknowledge;
import systems.kinau.fishingbot.network.protocol.login.PacketOutLoginPluginResponse;
import systems.kinau.fishingbot.network.protocol.login.PacketOutLoginStart;
import systems.kinau.fishingbot.network.protocol.play.PacketOutAcknowledgeConfiguration;
import systems.kinau.fishingbot.network.utils.CryptManager;
import systems.kinau.fishingbot.utils.UUIDUtils;

import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.util.Arrays;

public class LoginModule extends Module implements Listener {

    @Getter private String userName;

    public LoginModule(String userName) {
        this.userName = userName;
        FishingBot.getInstance().getCurrentBot().getEventManager().registerListener(this);
    }

    @Override
    public void onEnable() {
        FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutLoginStart(getUserName()));
    }

    @Override
    public void onDisable() {
        FishingBot.getInstance().getCurrentBot().getEventManager().unregisterListener(this);
    }

    @EventHandler
    public void onEncryptionRequest(EncryptionRequestEvent event) {
        NetworkHandler networkHandler = FishingBot.getInstance().getCurrentBot().getNet();

        SecureRandom random = new SecureRandom();
        int protocolId = FishingBot.getInstance().getCurrentBot().getServerProtocol();

        if (protocolId >= ProtocolConstants.MC_26_4) {
            byte[] signature;
            try {
                String clientName = getUserName();
                KeyPair clientKeyPair = CryptManager.createNewKeyPair(random, protocolId);

                String serverName = event.getServerId();
                PublicKey serverKey = event.getPublicKey();
                String connectionParams = "a=" + serverName + ";b=" + clientName + ";protocol=" + protocolId;
                String authParams = "a=" + serverName + ";b=" + clientName;

                KeyAgreement keyAgreement = KeyAgreement.getInstance("XDH");
                keyAgreement.init(clientKeyPair.getPrivate(), NamedParameterSpec.X25519);
                keyAgreement.doPhase(serverKey, true);
                byte[] sharedSecret = keyAgreement.generateSecret();
                KDF kdf = KDF.getInstance("HKDF-SHA256");
                HKDFParameterSpec.Builder kdfExtract = HKDFParameterSpec.ofExtract()
                        .addIKM(sharedSecret)
                        .addSalt(Longs.toByteArray(event.getSalt()))
                        .addSalt(Bytes.concat(Longs.toByteArray(3195254534265565831L), Longs.toByteArray(8302438179253405948L), Longs.toByteArray(6794457759077931664L)));
                SecretKey aToB = kdf.deriveKey("AES", kdfExtract.thenExpand(("a_to_b;" + connectionParams).getBytes(StandardCharsets.UTF_8), 16));
                SecretKey bToA = kdf.deriveKey("AES", kdfExtract.thenExpand(("b_to_a;" + connectionParams).getBytes(StandardCharsets.UTF_8), 16));
                SecretKey authSignatureKey = kdf.deriveKey(
                        "HmacSHA256", kdfExtract.thenExpand(("authenticate;" + authParams).getBytes(StandardCharsets.UTF_8), 32)
                );
                SecretKey integritySignatureKey = kdf.deriveKey(
                        "HmacSHA256", kdfExtract.thenExpand(("verify;" + authParams).getBytes(StandardCharsets.UTF_8), 32)
                );

                {
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(integritySignatureKey);
                    mac.update(Ints.toByteArray(protocolId));
                    mac.update((byte) 43);
                    mac.update(Longs.toByteArray(event.getSalt()));
                    mac.update((byte) 43);
                    mac.update((byte) (event.isShouldAuthenticate() ? 1 : 2));
                    mac.update((byte) 43);
                    mac.update(serverName.getBytes(StandardCharsets.UTF_8));
                    mac.update((byte) 43);
                    mac.update(serverKey.getEncoded());
                    mac.update((byte) 43);
                    mac.update(clientName.getBytes(StandardCharsets.UTF_8));
                    mac.update((byte) 43);
                    mac.update(clientKeyPair.getPublic().getEncoded());
                    signature = mac.doFinal();
                }

                if (event.isShouldAuthenticate()) {
                    byte[] authDigest;

                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(authSignatureKey);
                    mac.update(serverKey.getEncoded());
                    mac.update((byte)43);
                    mac.update(clientKeyPair.getPublic().getEncoded());
                    authDigest = mac.doFinal();
                    String hexStr = Base32.builder().setHexEncodeTable(true).get().encodeToString(Arrays.copyOf(authDigest, 25));
                    sendSessionRequest(FishingBot.getInstance().getCurrentBot().getAuthData().getUuid(), FishingBot.getInstance().getCurrentBot().getAuthData().getAccessToken(), hexStr);
                }

                networkHandler.sendPacket(new PacketOutEncryptionResponse(clientKeyPair.getPublic(), signature));
            } catch (Exception e) {
                throw new IllegalStateException("Protocol error", e);
            }
        } else {
            // Set public key
            networkHandler.setPublicKey(event.getPublicKey());

            // Generate & Set secret key
            SecretKey secretKey = CryptManager.createNewSharedKey(random, protocolId);
            networkHandler.setSecretKey(secretKey);

            byte[] serverIdHash = CryptManager.getServerIdHash(event.getServerId().trim(), event.getPublicKey(), secretKey);
            if (serverIdHash == null) {
                FishingBot.getI18n().severe("module-login-hash-error");
                FishingBot.getInstance().getCurrentBot().setRunning(false);
                return;
            }

            String var5 = new BigInteger(serverIdHash).toString(16);
            sendSessionRequest(FishingBot.getInstance().getCurrentBot().getAuthData().getUuid(), FishingBot.getInstance().getCurrentBot().getAuthData().getAccessToken(), var5);

            networkHandler.sendPacket(new PacketOutEncryptionResponse(event.getServerId(), event.getPublicKey(), event.getVerifyToken(), secretKey));
            networkHandler.activateEncryption();
            networkHandler.decryptInputStream();
        }
    }

    @EventHandler
    public void onLoginDisconnect(LoginDisconnectEvent event) {
        FishingBot.getI18n().severe("module-login-failed", event.getErrorMessage());
        FishingBot.getInstance().getCurrentBot().setRunning(false);
        FishingBot.getInstance().getCurrentBot().setAuthData(null);
    }

    @EventHandler
    public void onSetCompression(SetCompressionEvent event) {
        FishingBot.getInstance().getCurrentBot().getNet().setThreshold(event.getThreshold());
    }

    @EventHandler
    public void onLoginPluginRequest(LoginPluginRequestEvent event) {
        FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutLoginPluginResponse(event.getMsgId(), false, null));
    }

    @EventHandler
    public void onLoginSuccess(LoginSuccessEvent event) {
        FishingBot.getI18n().info("module-login-successful", event.getUserName(), event.getUuid().toString());
        if (FishingBot.getInstance().getCurrentBot().getServerProtocol() < ProtocolConstants.MC_1_20_2) {
            FishingBot.getInstance().getCurrentBot().getNet().setState(ProtocolState.PLAY);
        } else {
            FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutLoginAcknowledge());
            FishingBot.getInstance().getCurrentBot().getEventManager().callEvent(new ConfigurationStartEvent());
        }
        FishingBot.getInstance().getCurrentBot().getPlayer().setUuid(event.getUuid());
    }

    @EventHandler
    public void onConfigurationStart(ConfigurationStartEvent event) {
        if (FishingBot.getInstance().getCurrentBot() != null && FishingBot.getInstance().getCurrentBot().getNet() != null
                && FishingBot.getInstance().getCurrentBot().getNet().getState() == ProtocolState.PLAY)
            FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutAcknowledgeConfiguration());
        FishingBot.getInstance().getCurrentBot().getNet().setState(ProtocolState.CONFIGURATION);
    }

    @EventHandler
    public void onConfigurationFinish(ConfigurationFinishEvent event) {
        FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutPluginMessage("minecraft:brand", (out, protocol) -> Packet.writeString("fishingbot", out)));
        FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutFinishConfiguration());
        FishingBot.getInstance().getCurrentBot().getNet().setState(ProtocolState.PLAY);
    }

    @EventHandler
    public void onKnownPacksRequested(KnownPacksRequestedEvent event) {
        FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutKnownPacks(event.getKnownPacks()));
    }

    @EventHandler
    public void onCodeOfConduct(CodeOfConductEvent event) {
        if (FishingBot.getInstance().getConfig().isAutoAcceptCodeOfConduct()) {
            FishingBot.getI18n().info("acknowledged-code-of-conduct");
            FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutCodeOfConduct());
            return;
        }
        int hash = event.getCodeOfConduct().hashCode();
        if (FishingBot.getInstance().getConfig().getLatestCodeOfConduct() == hash) {
            FishingBot.getI18n().info("acknowledged-code-of-conduct");
            FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutCodeOfConduct());
            return;
        }
        FishingBot.getInstance().getCurrentBot().setCurrentCodeOfConduct(hash);
        FishingBot.getI18n().info("received-code-of-conduct", event.getCodeOfConduct());
        if (FishingBot.getInstance().getMainGUI() != null) {
            FishingBot.getInstance().getMainGUIController().openCodeOfConduct(event.getCodeOfConduct(), accept -> {
                if (!accept) {
                    FishingBot.getInstance().stopBot(true);
                    FishingBot.getI18n().info("rejected-code-of-conduct");
                    return;
                }
                FishingBot.getI18n().info("acknowledged-code-of-conduct");
                FishingBot.getInstance().getCurrentBot().getNet().sendPacket(new PacketOutCodeOfConduct());
            }, saved -> {
                if (!saved) return;
                FishingBot.getInstance().getConfig().setLatestCodeOfConduct(hash);
                FishingBot.getInstance().getConfig().save();
                FishingBot.getInstance().getCurrentBot().getConfig().setLatestCodeOfConduct(hash);
                FishingBot.getInstance().getCurrentBot().getConfig().save();
            });
        }
    }

    private String sendSessionRequest(String profileId, String accessToken, String serverId) {
        try {
            JsonObject requestData = new JsonObject();
            requestData.addProperty("accessToken", accessToken);
            requestData.addProperty("selectedProfile", UUIDUtils.withoutDashes(profileId));
            requestData.addProperty("serverId", serverId);
            HttpRequest request = HttpRequest.newBuilder()
                    .header("Content-Type", "application/json")
                    .uri(URI.create("https://sessionserver.mojang.com/session/minecraft/join"))
                    .POST(HttpRequest.BodyPublishers.ofString(requestData.toString()))
                    .build();
            try (HttpClient client = HttpClient.newBuilder().build()) {
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                FishingBot.getLog().info("STATUS CODE: " + response.statusCode());
                FishingBot.getLog().info("RESPONSE BODY: " + response.body());
                return response.body();
            }
        } catch (IOException | InterruptedException ex) {
            ex.printStackTrace();
            return "";
        }
    }
}
