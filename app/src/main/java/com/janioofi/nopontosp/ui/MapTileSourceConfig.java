package com.janioofi.nopontosp.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.TextView;
import android.widget.Toast;

import com.janioofi.nopontosp.R;

import org.osmdroid.tileprovider.tilesource.ITileSource;
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase;
import org.osmdroid.tileprovider.tilesource.TileSourceFactory;
import org.osmdroid.util.MapTileIndex;
import org.osmdroid.views.MapView;

final class MapTileSourceConfig {
    private static final String PREFERENCES = "map_preferences";
    private static final String KEY_STYLE = "map_style";
    private static final String KEY_MAPTILER_API_KEY = "maptiler_api_key";
    private static final String STYLE_BASE = "base";
    private static final String STYLE_SATELLITE_HYBRID = "satellite_hybrid";
    private static final String STYLE_STREETS = "streets";

    private MapTileSourceConfig() {
    }

    static void updateMap(Context context, MapView mapView, TextView attribution, TextView layerButton) {
        String style = selectedStyle(context);
        String apiKey = apiKey(context);
        if (apiKey.isEmpty() && !STYLE_BASE.equals(style)) {
            style = STYLE_BASE;
            preferences(context).edit().putString(KEY_STYLE, STYLE_BASE).apply();
        }
        mapView.setTileSource(tileSource(style, apiKey));
        attribution.setText(attributionResource(apiKey));
        layerButton.setText(context.getString(R.string.map_layer_button, styleName(context, style)));
        mapView.invalidate();
    }

    static boolean hasApiKey(Context context) {
        return !apiKey(context).isEmpty();
    }

    static void saveApiKey(Context context, String apiKey) {
        preferences(context).edit().putString(KEY_MAPTILER_API_KEY, apiKey.trim()).apply();
    }

    static void removeApiKey(Context context) {
        preferences(context).edit()
                .remove(KEY_MAPTILER_API_KEY)
                .putString(KEY_STYLE, STYLE_BASE)
                .apply();
    }

    static void showStyleChooser(Activity activity, MapView mapView, TextView attribution,
                                 TextView layerButton) {
        String[] styles = {
                STYLE_BASE,
                STYLE_SATELLITE_HYBRID,
                STYLE_STREETS
        };
        String[] names = {
                activity.getString(R.string.map_layer_base),
                activity.getString(R.string.map_layer_satellite_hybrid),
                activity.getString(R.string.map_layer_streets)
        };
        String currentStyle = selectedStyle(activity);
        int selectedIndex = 0;
        for (int i = 0; i < styles.length; i++) {
            if (styles[i].equals(currentStyle)) {
                selectedIndex = i;
                break;
            }
        }

        new AlertDialog.Builder(activity)
                .setTitle(R.string.map_layer_title)
                .setSingleChoiceItems(names, selectedIndex, (dialog, which) -> {
                    if (which != 0 && !hasApiKey(activity)) {
                        Toast.makeText(activity, R.string.map_layer_requires_key, Toast.LENGTH_LONG).show();
                        dialog.dismiss();
                        return;
                    }
                    activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                            .edit()
                            .putString(KEY_STYLE, styles[which])
                            .apply();
                    updateMap(activity, mapView, attribution, layerButton);
                    dialog.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static String selectedStyle(Context context) {
        return preferences(context)
                .getString(KEY_STYLE, STYLE_BASE);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    private static String apiKey(Context context) {
        return preferences(context).getString(KEY_MAPTILER_API_KEY, "").trim();
    }

    private static ITileSource tileSource(String style, String apiKey) {
        if (apiKey.isEmpty()) {
            return TileSourceFactory.MAPNIK;
        }

        String mapId;
        String extension;
        if (STYLE_SATELLITE_HYBRID.equals(style)) {
            mapId = "hybrid";
            extension = ".jpg";
        } else if (STYLE_STREETS.equals(style)) {
            mapId = "streets-v2";
            extension = ".png";
        } else {
            mapId = "openstreetmap";
            extension = ".png";
        }
        String imageSuffix = extension + "?key=" + apiKey;
        return new OnlineTileSourceBase(
                "MapTiler " + mapId,
                0,
                20,
                256,
                imageSuffix,
                new String[]{"https://api.maptiler.com/maps/" + mapId + "/256/"}
        ) {
            @Override
            public String getTileURLString(long tileIndex) {
                return getBaseUrl()
                        + MapTileIndex.getZoom(tileIndex) + "/"
                        + MapTileIndex.getX(tileIndex) + "/"
                        + MapTileIndex.getY(tileIndex)
                        + imageSuffix;
            }
        };
    }

    private static int attributionResource(String apiKey) {
        return apiKey.isEmpty()
                ? R.string.map_attribution_light
                : R.string.map_attribution_maptiler;
    }

    private static String styleName(Context context, String style) {
        if (STYLE_SATELLITE_HYBRID.equals(style)) {
            return context.getString(R.string.map_layer_satellite_hybrid);
        }
        if (STYLE_STREETS.equals(style)) {
            return context.getString(R.string.map_layer_streets);
        }
        return context.getString(R.string.map_layer_base);
    }
}
