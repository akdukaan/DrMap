package org.acornmc.drmap;

import com.google.gson.JsonPrimitive;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.internal.platform.WorldGuardPlatform;
import com.sk89q.worldguard.protection.regions.RegionContainer;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import me.ryanhamshire.GriefPrevention.GriefPrevention;
import org.acornmc.drmap.configuration.Config;
import org.acornmc.drmap.configuration.Lang;
import org.acornmc.drmap.picture.Picture;
import org.acornmc.drmap.picture.PictureManager;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapView;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;

public class Util {

    // As many empty maps as a player can carry (36 slots and the off hand)
    public static final int MAX_MAPS = 37 * 64;
    // Limits so that a bad link can't fill up the server's memory
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final long MAX_IMAGE_PIXELS = 8192L * 8192L;

    public static boolean isDrMap(ItemStack item) {
        if (item == null) return false;
        final Material frameContent = item.getType();
        if (frameContent != Material.FILLED_MAP) return false;
        Plugin plugin = DrMap.getInstance();
        NamespacedKey key = new NamespacedKey(plugin, "drmap-author");
        ItemMeta itemMeta = item.getItemMeta();
        if (itemMeta == null) return false;
        PersistentDataContainer container = itemMeta.getPersistentDataContainer();
        return container.has(key, PersistentDataType.STRING);

    }

    public static void sendDiscordEmbed(String playerName, String link) {
        if (Config.DISCORD_LOGGING_WEBHOOK.equals("")) return;
        try {
            URL url = new URL(Config.DISCORD_LOGGING_WEBHOOK);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setDoOutput(true);
            String message = Lang.IMAGE_CREATED_BY_PLAYER.replace("{player}", playerName);

            String jsonPayload = "{\n" +
                    "  \"content\": \"\",\n" +
                    "  \"embeds\": [\n" +
                    "    {\n" +
                    "      \"title\": \"DrMap\",\n" +
                    "      \"description\": " + new JsonPrimitive(message) + ",\n" +
                    "      \"color\": 16711680,\n" +
                    "      \"image\": {\n" +
                    "        \"url\": " + new JsonPrimitive(link) + "\n" +
                    "      }\n" +
                    "    }\n" +
                    "  ]\n" +
                    "}";

            try (OutputStream os = connection.getOutputStream()) {
                byte[] input = jsonPayload.getBytes(StandardCharsets.UTF_8);
                os.write(input, 0, input.length);
            }

            int responseCode = connection.getResponseCode();
            if (responseCode != HttpURLConnection.HTTP_OK && responseCode != HttpURLConnection.HTTP_NO_CONTENT) {
                DrMap.getInstance().getLogger().warning("Failed to send Discord embed. Response code: " + responseCode);
            }

            connection.disconnect();
        } catch (Exception ignored) {}
    }

    /**
     * Check with protection plugins to see if the player can edit the block
     * @param player
     * @param location
     * @param material
     * @return null if the player is allowed to edit the block or an error message if they can't
     */
    public static String getBlockProtection(Player player, Location location, Material material) {
        PluginManager pluginManager = Bukkit.getServer().getPluginManager();

        // Check with GriefPrevention
        String griefPreventionProtection = checkGriefPrevention(pluginManager, player, location, material);
        if (griefPreventionProtection != null)
            return griefPreventionProtection;

        // Check with WorldGuard
        String worldGuardProtection = checkWorldGuard(pluginManager, player, location);
        if (worldGuardProtection != null)
            return worldGuardProtection;

        return null;
    }

    private static String checkGriefPrevention(PluginManager pluginManager, Player player, Location location, Material material) {
        Plugin griefPreventionPlugin = pluginManager.getPlugin("GriefPrevention");
        if (griefPreventionPlugin != null && griefPreventionPlugin.isEnabled())
            return GriefPrevention.instance.allowBuild(player, location, material);

        return null;
    }

    private static String checkWorldGuard(PluginManager pluginManager, Player player, Location location) {
        Plugin worldGuardPlugin = pluginManager.getPlugin("WorldGuard");
        if (worldGuardPlugin != null && worldGuardPlugin.isEnabled()) {
            WorldGuard worldGuard = WorldGuard.getInstance();
            WorldGuardPlatform platform = worldGuard.getPlatform();

            LocalPlayer localPlayer = WorldGuardPlugin.inst().wrapPlayer(player);
            RegionContainer container = platform.getRegionContainer();
            RegionQuery query = container.createQuery();
            com.sk89q.worldedit.util.Location worldEditLocation = BukkitAdapter.adapt(location);

            // Check if the player has bypass permission
            if (platform.getSessionManager().hasBypass(localPlayer, localPlayer.getWorld())) {
                return null;
            }

            // Check if the player has build permission
            if (!query.testBuild(worldEditLocation, localPlayer)) {
                return "You do not have permission to build here!";
            }
        }
        return null;
    }

    public static List<ItemStack> makeMaps(Image[][] images, Player player, String source) {
        List<ItemStack> maps = new LinkedList<>();
        DrMap plugin = DrMap.getInstance();
        // Every part must share one creation time, since magic placing matches parts by it
        long creation = System.currentTimeMillis() / 1000L;
        for (int j = 0; j < images[0].length; j++) {
            for (int i = 0; i < images.length; i++) {
                MapView mapView = Bukkit.createMap(Bukkit.getWorlds().get(0));
                if (!PictureManager.INSTANCE.saveImage(images[i][j], mapView.getId())) {
                    plugin.getLogger().warning("Could not save image to disk: " + mapView.getId() + ".png");
                    return null;
                }

                Picture picture = new Picture(images[i][j], mapView);
                PictureManager.INSTANCE.addPicture(picture);

                ItemStack map = new ItemStack(Material.FILLED_MAP);
                MapMeta meta = (MapMeta) map.getItemMeta();
                if (meta == null) {
                    return null;
                }
                meta.setMapView(picture.getMapView());

                // Mark the meta
                NamespacedKey key = new NamespacedKey(plugin, "drmap-author");
                meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, player.getUniqueId().toString());
                NamespacedKey keyCreation = new NamespacedKey(plugin, "drmap-creation");
                meta.getPersistentDataContainer().set(keyCreation, PersistentDataType.LONG, creation);
                NamespacedKey keyPart = new NamespacedKey(plugin, "drmap-part");
                meta.getPersistentDataContainer().set(keyPart, PersistentDataType.INTEGER_ARRAY, new int[]{i, j, images.length - 1, images[0].length - 1});
                NamespacedKey keySource = new NamespacedKey(plugin, "drmap-source");
                meta.getPersistentDataContainer().set(keySource, PersistentDataType.STRING, source);
                map.setItemMeta(meta);

                maps.add(map);
            }
        }
        return maps;
    }

    public static Image[][] divideImageFitFill(BufferedImage image, int width, int height, Color finalBackground) {
        Image[][] images = new Image[width][height];
        for (int h = 0; h < height; h++) {
            for (int w = 0; w < width; w++) {
                BufferedImage bufferedImage = image.getSubimage(w * image.getWidth() / width, h * image.getHeight() / height, Math.max(1, image.getWidth() / width), Math.max(1, image.getHeight() / height));
                Image stretchedPart = bufferedImage.getScaledInstance(128, 128, Image.SCALE_DEFAULT);

                BufferedImage newImage = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g2d = newImage.createGraphics();
                // Set background
                if (finalBackground != null) {
                    g2d.setPaint(finalBackground);
                    g2d.fillRect(0, 0, 128, 128);
                }
                g2d.fillRect(0, 0, 128, 128);

                g2d.drawImage(stretchedPart, 0, 0, null);
                g2d.dispose();

                images[w][h] = newImage.getScaledInstance(128, 128, 1);
            }
        }
        return images;
    }

    public static Image[][] divideImageFitContain(BufferedImage image, int width, int height, Color finalBackground) {
        Image[][] images = new Image[width][height];

        int imageWidth = image.getWidth();
        int imageHeight = image.getHeight();
        int frameWidth = 128 * width;
        int frameHeight = 128 * height;
        double imageAspectRatio = (double) imageWidth / imageHeight;
        double frameAspectRatio = (double) frameWidth / frameHeight;
        int containedWidth;
        int containedHeight;
        if (imageAspectRatio >= frameAspectRatio) {
            containedWidth = frameWidth;
            containedHeight = Math.max(1, (int) Math.floor(containedWidth / imageAspectRatio));
        } else {
            containedHeight = frameHeight;
            containedWidth = Math.max(1, (int) Math.floor(containedHeight * imageAspectRatio));
        }

        Image resizedImage = image.getScaledInstance(containedWidth, containedHeight, Image.SCALE_DEFAULT);
        for (int h = 0; h < height; h++) {
            for (int w = 0; w < width; w++) {
                BufferedImage newImage = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);

                // Draw the corresponding part of the resized image
                int heightModifier = 0;
                int widthModifier = 0;
                if (frameHeight > containedHeight) {
                    heightModifier = (frameHeight - containedHeight) / 2;
                }
                if (frameWidth > containedWidth) {
                    widthModifier = (frameWidth - containedWidth) / 2;
                }
                int sourceX = 128 * w - widthModifier ;
                int sourceY = 128 * h - heightModifier;

                Graphics2D g2d = newImage.createGraphics();
                // Set background
                if (finalBackground != null) {
                    g2d.setPaint(finalBackground);
                    g2d.fillRect(0, 0, 128, 128);
                }
                g2d.drawImage(resizedImage, 0, 0, 128, 128, sourceX, sourceY, sourceX+128, sourceY+128, null);
                g2d.dispose();

                images[w][h] = newImage;
            }
        }
        return images;
    }

    public static Image[][] divideImageFitCover(BufferedImage image, int width, int height, Color finalBackground) {
        Image[][] images = new Image[width][height];

        int imageWidth = image.getWidth();
        int imageHeight = image.getHeight();
        int frameWidth = 128 * width;
        int frameHeight = 128 * height;
        double imageAspectRatio = (double) imageWidth / imageHeight;
        double frameAspectRatio = (double) frameWidth / frameHeight;

        // Crop to the shape of the frame first, so that what is left can be scaled to fit it exactly
        int croppedWidth = imageWidth;
        int croppedHeight = imageHeight;
        if (imageAspectRatio >= frameAspectRatio) { // I want it to cut off the sides
            croppedWidth = Math.max(1, (int) Math.floor(imageHeight * frameAspectRatio));
        } else { // I want it to cut from top and bottom
            croppedHeight = Math.max(1, (int) Math.floor(imageWidth / frameAspectRatio));
        }
        BufferedImage croppedImage = image.getSubimage((imageWidth - croppedWidth) / 2, (imageHeight - croppedHeight) / 2, croppedWidth, croppedHeight);

        Image resizedImage = croppedImage.getScaledInstance(frameWidth, frameHeight, Image.SCALE_DEFAULT);
        for (int h = 0; h < height; h++) {
            for (int w = 0; w < width; w++) {
                BufferedImage newImage = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);

                // Draw the corresponding part of the resized image
                int sourceX = 128 * w;
                int sourceY = 128 * h;

                Graphics2D g2d = newImage.createGraphics();
                // Set background
                if (finalBackground != null) {
                    g2d.setPaint(finalBackground);
                    g2d.fillRect(0, 0, 128, 128);
                }
                g2d.drawImage(resizedImage, 0, 0, 128, 128, sourceX, sourceY, sourceX+128, sourceY+128, null);
                g2d.dispose();

                images[w][h] = newImage;
            }
        }
        return images;
    }

    public static void removeFromInventory(Player player, Material material, int removeAmount) {
        for (ItemStack is : player.getInventory().getContents()) {
            if (removeAmount <= 0) {
                return;
            }
            if (is != null) {
                if (is.getType() == material) {
                    // If the stack has more than we need to remove, reduce the size of the stack
                    if (is.getAmount() >= removeAmount) {
                        is.setAmount(is.getAmount() - removeAmount);
                        return;
                    } else {
                        // If we need to remove more than the entire stack, delete the stack and keep going
                        removeAmount -= is.getAmount();
                        is.setAmount(0);
                    }
                }
            }
        }
    }

    public static boolean playerHas(Player player, Material material, long count) {
        if (count == 0) {
            return true;
        }
        int playerHas = 0;
        for (ItemStack itemStack : player.getInventory().getContents()) {
            if (itemStack != null && itemStack.getType() == material) {
                playerHas += itemStack.getAmount();
                if (playerHas >= count) {
                    return true;
                }
            }
        }
        return false;
    }

    public static BufferedImage downloadImage(String link) {
        HttpURLConnection con = null;
        InputStream in = null;
        try {
            URL url = new URL(link);
            con = openImageConnection(url);
            // Java doesn't follow redirects from http to https by itself
            for (int i = 0; i < 5 && con.getResponseCode() / 100 == 3 && con.getHeaderField("Location") != null; i++) {
                url = new URL(con.getURL(), con.getHeaderField("Location"));
                con.disconnect();
                con = openImageConnection(url);
            }
            in = con.getInputStream();
            byte[] data = in.readNBytes(MAX_IMAGE_BYTES + 1);
            if (data.length > MAX_IMAGE_BYTES) return null;
            return readImage(data);
        } catch (Exception e) {
            return null;
        } finally {
            if(in != null) {
                try {
                    in.close();
                } catch(IOException ex) {
                    ex.printStackTrace();
                }
            }
            if(con != null) {
                con.disconnect();
            }
        }
    }

    private static HttpURLConnection openImageConnection(URL url) throws IOException {
        // Anything that isn't http or https (such as file:) fails this cast before it is read
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setConnectTimeout(5000);
        con.setReadTimeout(5000);
        return con;
    }

    private static BufferedImage readImage(byte[] data) throws IOException {
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                // Check the size before decoding, as a small file can decode into a huge image
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS) return null;
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    public static void fillMaps(Player player, Image[][] images, String url) {
        // They may have left while the image was downloading
        if (!player.isOnline()) return;

        int amount = images.length * images[0].length;
        if (player.getGameMode() == GameMode.CREATIVE) {
            amount = 0;
        }
        if (!playerHas(player, Material.MAP, amount)) {
            Lang.sendMessage(player, Lang.NOT_ENOUGH_MAPS.replace("{required}", String.valueOf(amount)));
            return;
        }

        List<ItemStack> maps = makeMaps(images, player, url);
        if (maps == null) return;

        //Remove empty maps
        removeFromInventory(player, Material.MAP, amount);

        // Give filled maps
        for (ItemStack is : maps) {
            player.getInventory().addItem(is).forEach((index, item) -> {
                Item drop = player.getWorld().dropItem(player.getLocation(), item);
                drop.setPickupDelay(0);
                drop.setOwner(player.getUniqueId());
            });
        }

        Lang.sendMessage(player, Lang.IMAGE_CREATED);
        String playerName = player.getName();
        Bukkit.getScheduler().runTaskAsynchronously(DrMap.getInstance(), () -> sendDiscordEmbed(playerName, url));
    }

}
