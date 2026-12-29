package dev.emortal.tnt.core.util;


public class FoliaUtil {
  
    private static final boolean FOLIA = checkFolia();
    private static final boolean CANVAS = checkCanvas();

    public static boolean isFolia() {
        return FOLIA;
    }

    public static boolean isCanvas() {
        return CANVAS;
    }

    private static boolean checkFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static boolean checkCanvas() {
        try {
            Class.forName("io.canvasmc.canvas.GlobalConfiguration");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

}
