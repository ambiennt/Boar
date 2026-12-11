package ac.boar.anticheat.data.enchantment;

public enum Enchantment {
    DEPTH_STRIDER,
    RIPTIDE,
    SOUL_SPEED,
    SWIFT_SNEAK,
    QUICK_CHARGE;

    public static Enchantment byId(int id) {
        return EnchantmentInst.provider().byId(id);
    }
}
