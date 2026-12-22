package ru.nosmiworld.nosmiauction;

import net.md_5.bungee.api.ChatColor;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.*;
import java.text.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.*;
import java.util.stream.Collectors;

public class NosmiAuction extends JavaPlugin implements Listener {
    private static final Pattern HEX = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final String GUI_MAIN = "&f\uF808\uE100";
    private static final String GUI_CATS = "&f\uF808\uE101";
    private static final String GUI_CONFIRM = "&f\uF808\uE102";
    private static final long EXPIRE_MS = 86400000L;

    private Economy economy;
    private File dataFile;
    private final List<AuctionLot> activeLots = new CopyOnWriteArrayList<>();
    private final Map<UUID, List<ItemStack>> expiredStorage = new HashMap<>();
    private NamespacedKey lotIdKey;

    @Override
    public void onEnable() {
        if (!setupEconomy()) {
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        lotIdKey = new NamespacedKey(this, "lot_uuid");
        Bukkit.getPluginManager().registerEvents(this, this);
        loadData();
        new BukkitRunnable() {
            @Override
            public void run() {
                long now = System.currentTimeMillis();
                boolean changed = false;
                for (AuctionLot lot : activeLots) {
                    if (now - lot.createdAt >= EXPIRE_MS) {
                        activeLots.remove(lot);
                        expiredStorage.computeIfAbsent(lot.sellerUuid, k -> new ArrayList<>()).add(lot.item.clone());
                        changed = true;
                    }
                }
                if (changed) saveDataAsync();
            }
        }.runTaskTimer(this, 600L, 600L);
    }

    @Override
    public void onDisable() { saveDataSync(); }

    public enum Category {
        ALL("Все товары", Material.NETHER_STAR),
        COMBAT("Оружие и Броня", Material.DIAMOND_SWORD),
        TOOLS("Инструменты", Material.NETHERITE_PICKAXE),
        BLOCKS("Блоки", Material.GRASS_BLOCK),
        POTIONS("Зелья и Еда", Material.POTION),
        SPECIAL("Артефакты и Разное", Material.TOTEM_OF_UNDYING);
        final String title; final Material icon;
        Category(String t, Material i) { title = t; icon = i; }
    }

    private record MainHolder(int page, Category cat, boolean mine) implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }
    private static class CatHolder implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }
    private static class StorageHolder implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }
    private record ConfirmHolder(AuctionLot lot) implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }
    public record AuctionLot(UUID id, UUID sellerUuid, String sellerName, ItemStack item, double price, long createdAt) {}
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        if (args.length == 0) {
            openMain(p, 0, Category.ALL, false);
            return true;
        }
        if (args[0].equalsIgnoreCase("sell")) {
            if (args.length < 2) {
                p.sendMessage(color("&#FFB700Использование: &f/ah sell <цена>"));
                return true;
            }
            ItemStack hand = p.getInventory().getItemInMainHand();
            if (hand.getType() == Material.AIR) {
                p.sendMessage(color("&cВозьмите предмет в руку!"));
                return true;
            }
            double price;
            try {
                price = Double.parseDouble(args[1].replace(",", "."));
            } catch (NumberFormatException e) {
                p.sendMessage(color("&cНеверная цена!"));
                return true;
            }
            if (price < 1 || price > 1_000_000_000) {
                p.sendMessage(color("&cЦена от 1$ до 1,000,000,000$!"));
                return true;
            }
            int limit = getMaxLots(p);
            long cur = activeLots.stream().filter(l -> l.sellerUuid.equals(p.getUniqueId())).count();
            if (cur >= limit) {
                p.sendMessage(color("&cЛимит лотов: &f" + cur + "/" + limit));
                return true;
            }
            AuctionLot lot = new AuctionLot(UUID.randomUUID(), p.getUniqueId(), p.getName(), hand.clone(), price, System.currentTimeMillis());
            p.getInventory().setItemInMainHand(new ItemStack(Material.AIR));
            activeLots.add(0, lot);
            saveDataAsync();
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
            p.sendMessage(color("&#55FF55✔ Выставлено за &#FFD700" + formatMoney(price) + "$"));
            return true;
        }
        openMain(p, 0, Category.ALL, false);
        return true;
    }

    private void openMain(Player p, int page, Category cat, boolean onlyMine) {
        List<AuctionLot> filtered = activeLots.stream()
                .filter(l -> !onlyMine || l.sellerUuid.equals(p.getUniqueId()))
                .filter(l -> cat == Category.ALL || detectCategory(l.item) == cat)
                .collect(Collectors.toList());

        int totalPages = Math.max(1, (int) Math.ceil(filtered.size() / 45.0));
        int safePage = Math.max(0, Math.min(page, totalPages - 1));

        Inventory inv = Bukkit.createInventory(new MainHolder(safePage, cat, onlyMine), 54, color(GUI_MAIN));

        int start = safePage * 45;
        for (int i = 0; i < 45 && (start + i) < filtered.size(); i++) {
            AuctionLot lot = filtered.get(start + i);
            ItemStack display = lot.item.clone();
            ItemMeta meta = display.getItemMeta();
            if (meta != null) {
                List<String> lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                lore.add("");
                lore.add(color("&#FFB700╔════════════════════════════╗"));
                lore.add(color("&#FFD700║ &fПродавец: &#55FF55" + lot.sellerName));
                lore.add(color("&#FFD700║ &fЦена: &#FFD700&l" + formatMoney(lot.price) + "$"));
                lore.add(color("&#FFD700║ &fИстекает через: &e" + formatTimeLeft(lot.createdAt)));
                lore.add(color("&#FFB700╚════════════════════════════╝"));
                lore.add(lot.sellerUuid.equals(p.getUniqueId())
                        ? color("&c▶ Нажмите, чтобы снять товар с продажи")
                        : color("&a▶ Нажмите, чтобы купить товар"));
                meta.setLore(lore);
                meta.getPersistentDataContainer().set(lotIdKey, PersistentDataType.STRING, lot.id.toString());
                display.setItemMeta(meta);
            }
            inv.setItem(i, display);
        }

        inv.setItem(45, makeBtn(Material.CHEST, "&#FFD700&lМои товары",
                List.of("&7Показать только ваши лоты", "", onlyMine ? "&a✔ Сейчас включено" : "&e▶ Нажмите для фильтра")));

        int expiredCount = expiredStorage.getOrDefault(p.getUniqueId(), Collections.emptyList()).size();
        inv.setItem(46, makeBtn(Material.ENDER_CHEST, "&#FF5555&lСклад возврата &7(" + expiredCount + ")",
                List.of("&7Забрать непроданные вещи", "", "&e▶ Нажмите, чтобы открыть")));

        inv.setItem(48, makeBtn(Material.ARROW, "&#FFB700◀ Предыдущая страница",
                List.of("&7Страница: &f" + (safePage + 1) + "/" + totalPages)));
        inv.setItem(49, makeBtn(Material.PAPER, "&#FFD700&lСтраница " + (safePage + 1) + " / " + totalPages,
                List.of("&7Категория: &f" + cat.title, "&7Всего лотов: &f" + filtered.size())));
        inv.setItem(50, makeBtn(Material.ARROW, "&#FFB700Следующая страница ▶",
                List.of("&7Страница: &f" + (safePage + 1) + "/" + totalPages)));

        inv.setItem(52, makeBtn(Material.COMPASS, "&#55FFFF&lКатегории товаров",
                List.of("&7Текущая: &f" + cat.title, "", "&e▶ Нажмите для выбора раздела")));
        inv.setItem(53, makeBtn(Material.SUNFLOWER, "&#55FF55&lОбновить аукцион",
                List.of("&7Нажмите, чтобы обновить список")));

        p.openInventory(inv);
    }

    private void openCategories(Player p) {
        Inventory inv = Bukkit.createInventory(new CatHolder(), 54, color(GUI_CATS));
        List<Integer> slots = List.of(11, 13, 15, 20, 22, 24);
        List<Category> cats = List.of(Category.values());
        for (int i = 0; i < cats.size() && i < slots.size(); i++) {
            Category c = cats.get(i);
            long count = activeLots.stream().filter(l -> c == Category.ALL || detectCategory(l.item) == c).count();
            inv.setItem(slots.get(i), makeBtn(c.icon, "&#FFD700&l" + c.title,
                    List.of("&7Товаров в разделе: &f" + count, "", "&a▶ Нажмите, чтобы открыть")));
        }
        inv.setItem(31, makeBtn(Material.EMERALD_BLOCK, "&#55FF55&lКО ВСЕМ ТОВАРАМ",
                List.of("&7Вернуться в общий список аукциона")));
        p.openInventory(inv);
    }

    private void openStorage(Player p) {
        Inventory inv = Bukkit.createInventory(new StorageHolder(), 54, color("&#FFB700&lСклад возврата товаров"));
        List<ItemStack> items = expiredStorage.getOrDefault(p.getUniqueId(), Collections.emptyList());
        for (int i = 0; i < Math.min(45, items.size()); i++) {
            inv.setItem(i, items.get(i));
        }
        inv.setItem(49, makeBtn(Material.BARRIER, "&c◀ Назад в аукцион", List.of()));
        p.openInventory(inv);
    }

    private void openConfirm(Player p, AuctionLot lot) {
        Inventory inv = Bukkit.createInventory(new ConfirmHolder(lot), 27, color(GUI_CONFIRM));
        List<Integer> buySlots = List.of(0, 1, 2, 9, 10, 11, 18, 19, 20);
        List<Integer> cancelSlots = List.of(6, 7, 8, 15, 16, 17, 24, 25, 26);

        ItemStack buyBtn = makeBtn(Material.LIME_STAINED_GLASS_PANE, "&#55FF55&l✔ КУПИТЬ ТОВАР",
                List.of("&7Цена: &#FFD700" + formatMoney(lot.price) + "$", "&7Продавец: &f" + lot.sellerName));
        ItemStack cancelBtn = makeBtn(Material.RED_STAINED_GLASS_PANE, "&#FF5555&l✖ ОТМЕНА",
                List.of("&7Вернуться назад в аукцион"));

        for (int s : buySlots) inv.setItem(s, buyBtn);
        for (int s : cancelSlots) inv.setItem(s, cancelBtn);
        inv.setItem(13, lot.item.clone());
        p.openInventory(inv);
    }
    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        InventoryHolder holder = e.getInventory().getHolder();
        if (!(holder instanceof MainHolder || holder instanceof CatHolder || holder instanceof ConfirmHolder || holder instanceof StorageHolder)) return;

        e.setCancelled(true);
        if (e.getClickedInventory() == null || e.getClickedInventory() != e.getView().getTopInventory()) return;

        int slot = e.getSlot();

        if (holder instanceof MainHolder mh) {
            if (slot < 45 && e.getCurrentItem() != null && e.getCurrentItem().getType() != Material.AIR) {
                ItemMeta meta = e.getCurrentItem().getItemMeta();
                if (meta == null) return;
                String uuidStr = meta.getPersistentDataContainer().get(lotIdKey, PersistentDataType.STRING);
                if (uuidStr == null) return;

                UUID lotId = UUID.fromString(uuidStr);
                AuctionLot lot = activeLots.stream().filter(l -> l.id.equals(lotId)).findFirst().orElse(null);
                if (lot == null) {
                    p.sendMessage(color("&cЭтот товар уже купили или сняли!"));
                    openMain(p, mh.page(), mh.cat(), mh.mine());
                    return;
                }

                if (lot.sellerUuid.equals(p.getUniqueId())) {
                    if (p.getInventory().firstEmpty() == -1) {
                        p.sendMessage(color("&cОсвободите место в инвентаре!"));
                        return;
                    }
                    activeLots.remove(lot);
                    saveDataAsync();
                    p.getInventory().addItem(lot.item.clone());
                    p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 1f);
                    p.sendMessage(color("&#FFB700Вы сняли свой товар с продажи."));
                    openMain(p, mh.page(), mh.cat(), mh.mine());
                    return;
                }

                openConfirm(p, lot);
                return;
            }

            if (slot == 45) openMain(p, 0, mh.cat(), !mh.mine());
            else if (slot == 46) openStorage(p);
            else if (slot == 48 && mh.page() > 0) openMain(p, mh.page() - 1, mh.cat(), mh.mine());
            else if (slot == 50) openMain(p, mh.page() + 1, mh.cat(), mh.mine());
            else if (slot == 52) openCategories(p);
            else if (slot == 53) {
                p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.3f);
                openMain(p, mh.page(), mh.cat(), mh.mine());
            }
        } else if (holder instanceof CatHolder) {
            if (slot == 31) {
                openMain(p, 0, Category.ALL, false);
                return;
            }
            List<Integer> slots = List.of(11, 13, 15, 20, 22, 24);
            List<Category> cats = List.of(Category.values());
            for (int i = 0; i < slots.size() && i < cats.size(); i++) {
                if (slot == slots.get(i)) {
                    openMain(p, 0, cats.get(i), false);
                    return;
                }
            }
        } else if (holder instanceof StorageHolder) {
            if (slot == 49) {
                openMain(p, 0, Category.ALL, false);
                return;
            }
            List<ItemStack> items = expiredStorage.get(p.getUniqueId());
            if (items != null && slot < items.size()) {
                if (p.getInventory().firstEmpty() == -1) {
                    p.sendMessage(color("&cОсвободите место в инвентаре!"));
                    return;
                }
                ItemStack taken = items.remove(slot);
                saveDataAsync();
                p.getInventory().addItem(taken);
                p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 1f);
                openStorage(p);
            }
        } else if (holder instanceof ConfirmHolder ch) {
            List<Integer> buySlots = List.of(0, 1, 2, 9, 10, 11, 18, 19, 20);
            List<Integer> cancelSlots = List.of(6, 7, 8, 15, 16, 17, 24, 25, 26);

            if (cancelSlots.contains(slot)) {
                openMain(p, 0, Category.ALL, false);
                return;
            }
            if (buySlots.contains(slot)) {
                AuctionLot lot = ch.lot();
                if (!activeLots.contains(lot)) {
                    p.sendMessage(color("&cЭтот товар уже купили!"));
                    openMain(p, 0, Category.ALL, false);
                    return;
                }
                if (!economy.has(p, lot.price())) {
                    p.sendMessage(color("&cНедостаточно средств! Нужно: &#FFD700" + formatMoney(lot.price()) + "$"));
                    p.closeInventory();
                    return;
                }
                if (p.getInventory().firstEmpty() == -1) {
                    p.sendMessage(color("&cОсвободите место в инвентаре!"));
                    p.closeInventory();
                    return;
                }
                activeLots.remove(lot);
                economy.withdrawPlayer(p, lot.price());
                economy.depositPlayer(Bukkit.getOfflinePlayer(lot.sellerUuid()), lot.price());
                saveDataAsync();

                p.getInventory().addItem(lot.item().clone());
                p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.4f);
                p.sendMessage(color("&#55FF55✔ Вы успешно купили товар за &#FFD700" + formatMoney(lot.price()) + "$&a!"));

                Player seller = Bukkit.getPlayer(lot.sellerUuid());
                if (seller != null && seller.isOnline()) {
                    seller.sendMessage(color("&#FFD700[Аукцион] &fИгрок &#55FF55" + p.getName() + " &fкупил ваш товар за &#FFD700" + formatMoney(lot.price()) + "$&f!"));
                }
                openMain(p, 0, Category.ALL, false);
            }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        InventoryHolder holder = e.getInventory().getHolder();
        if (holder instanceof MainHolder || holder instanceof CatHolder || holder instanceof ConfirmHolder || holder instanceof StorageHolder) {
            e.setCancelled(true);
        }
    }
    private Category detectCategory(ItemStack item) {
        String name = item.getType().name();
        if (name.endsWith("_SWORD") || name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE") || name.endsWith("_LEGGINGS") || name.endsWith("_BOOTS") || name.equals("BOW") || name.equals("CROSSBOW") || name.equals("TRIDENT") || name.equals("SHIELD")) return Category.COMBAT;
        if (name.endsWith("_PICKAXE") || name.endsWith("_AXE") || name.endsWith("_SHOVEL") || name.endsWith("_HOE")) return Category.TOOLS;
        if (item.getType().isBlock()) return Category.BLOCKS;
        if (item.getType().isEdible() || name.contains("POTION") || name.equals("GOLDEN_APPLE") || name.equals("ENCHANTED_GOLDEN_APPLE")) return Category.POTIONS;
        return Category.SPECIAL;
    }

    private int getMaxLots(Player p) {
        for (int i = 50; i >= 1; i--) {
            if (p.hasPermission("nosmiah.limit." + i)) return i;
        }
        return 3;
    }

    private ItemStack makeBtn(Material mat, String name, List<String> lore) {
        ItemStack is = new ItemStack(mat);
        ItemMeta meta = is.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(name));
            if (!lore.isEmpty()) meta.setLore(lore.stream().map(this::color).collect(Collectors.toList()));
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS);
            is.setItemMeta(meta);
        }
        return is;
    }

    private String formatTimeLeft(long createdAt) {
        long left = Math.max(0, EXPIRE_MS - (System.currentTimeMillis() - createdAt));
        long hours = left / 3_600_000L;
        long mins = (left % 3_600_000L) / 60_000L;
        return hours + "ч " + mins + "м";
    }

    private String formatMoney(double val) {
        DecimalFormatSymbols sym = new DecimalFormatSymbols(Locale.US);
        sym.setGroupingSeparator(',');
        return new DecimalFormat("#,##0.##", sym).format(val);
    }

    private boolean setupEconomy() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        economy = rsp.getProvider();
        return economy != null;
    }

    private void loadData() {
        dataFile = new File(getDataFolder(), "auction.yml");
        if (!dataFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection lotsSec = cfg.getConfigurationSection("lots");
        if (lotsSec != null) {
            for (String key : lotsSec.getKeys(false)) {
                UUID id = UUID.fromString(key);
                UUID seller = UUID.fromString(lotsSec.getString(key + ".seller"));
                String name = lotsSec.getString(key + ".name", "Unknown");
                double price = lotsSec.getDouble(key + ".price");
                long time = lotsSec.getLong(key + ".time");
                ItemStack item = lotsSec.getItemStack(key + ".item");
                if (item != null) activeLots.add(new AuctionLot(id, seller, name, item, price, time));
            }
        }
        ConfigurationSection expSec = cfg.getConfigurationSection("expired");
        if (expSec != null) {
            for (String uStr : expSec.getKeys(false)) {
                UUID u = UUID.fromString(uStr);
                List<?> raw = expSec.getList(uStr);
                if (raw != null) {
                    List<ItemStack> list = new ArrayList<>();
                    for (Object o : raw) if (o instanceof ItemStack is) list.add(is);
                    expiredStorage.put(u, list);
                }
            }
        }
    }

    private void saveDataAsync() {
        Bukkit.getScheduler().runTaskAsynchronously(this, this::saveDataSync);
    }

    private synchronized void saveDataSync() {
        if (dataFile == null) dataFile = new File(getDataFolder(), "auction.yml");
        YamlConfiguration cfg = new YamlConfiguration();
        for (AuctionLot lot : activeLots) {
            String p = "lots." + lot.id;
            cfg.set(p + ".seller", lot.sellerUuid.toString());
            cfg.set(p + ".name", lot.sellerName);
            cfg.set(p + ".price", lot.price);
            cfg.set(p + ".time", lot.createdAt);
            cfg.set(p + ".item", lot.item);
        }
        for (Map.Entry<UUID, List<ItemStack>> e : expiredStorage.entrySet()) {
            if (!e.getValue().isEmpty()) cfg.set("expired." + e.getKey(), e.getValue());
        }
        try {
            cfg.save(dataFile);
        } catch (IOException ignored) {
        }
    }

    private String color(String text) {
        Matcher matcher = HEX.matcher(text);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(buffer, ChatColor.of("#" + matcher.group(1)).toString());
        }
        matcher.appendTail(buffer);
        return ChatColor.translateAlternateColorCodes('&', buffer.toString());
    }
}
