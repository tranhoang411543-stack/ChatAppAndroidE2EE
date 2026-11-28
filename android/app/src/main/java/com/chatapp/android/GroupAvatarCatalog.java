package com.chatapp.android;

/** Stable identifiers and bundled artwork for the group-avatar picker. */
public final class GroupAvatarCatalog {
    public static final String DEFAULT_ID = "monstera_leaf";

    private static final String[] IDS = {
            "monstera_leaf", "mountain_sunrise", "shiba_inu", "blue_whale", "rocket",
            "koi_fish", "crescent_moon", "fox", "cherry_blossom", "camping_tent"
    };
    private static final String[] LABELS = {
            "Lá nhiệt đới", "Bình minh trên núi", "Chó Shiba", "Cá voi", "Tên lửa",
            "Cá koi", "Trăng lưỡi liềm", "Cáo", "Hoa anh đào", "Lều cắm trại"
    };
    private static final int[] DRAWABLES = {
            R.drawable.group_avatar_monstera_leaf,
            R.drawable.group_avatar_mountain_sunrise,
            R.drawable.group_avatar_shiba_inu,
            R.drawable.group_avatar_blue_whale,
            R.drawable.group_avatar_rocket,
            R.drawable.group_avatar_koi_fish,
            R.drawable.group_avatar_crescent_moon,
            R.drawable.group_avatar_fox,
            R.drawable.group_avatar_cherry_blossom,
            R.drawable.group_avatar_camping_tent
    };

    private GroupAvatarCatalog() {
    }

    public static int size() {
        return IDS.length;
    }

    public static String idAt(int index) {
        return IDS[Math.floorMod(index, IDS.length)];
    }

    public static String labelAt(int index) {
        return LABELS[Math.floorMod(index, LABELS.length)];
    }

    public static int drawableAt(int index) {
        return DRAWABLES[Math.floorMod(index, DRAWABLES.length)];
    }

    public static int indexOf(String id) {
        if (id == null) return 0;
        for (int index = 0; index < IDS.length; index++) {
            if (IDS[index].equals(id)) return index;
        }
        return 0;
    }

    public static String normalizeId(String id) {
        return id != null && contains(id) ? id : DEFAULT_ID;
    }

    public static boolean contains(String id) {
        if (id == null) return false;
        for (String candidate : IDS) if (candidate.equals(id)) return true;
        return false;
    }

    public static int drawableFor(String id) {
        return drawableAt(indexOf(id));
    }
}
