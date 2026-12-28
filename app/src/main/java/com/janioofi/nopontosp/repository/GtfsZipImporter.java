package com.janioofi.nopontosp.repository;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Imports an official GTFS ZIP into private app storage without replacing a valid feed early. */
public final class GtfsZipImporter {
    private static final String DIRECTORY = "gtfs_import";
    private static final String STAGING = "gtfs_import_staging";
    private static final String BACKUP = "gtfs_import_backup";
    private static final long MAX_UNCOMPRESSED_BYTES = 160L * 1024L * 1024L;
    private static final Set<String> ALLOWED_FILES = new HashSet<>(Arrays.asList(
            "routes.txt", "trips.txt", "stops.txt", "stop_times.txt", "calendar.txt",
            "frequencies.txt", "shapes.txt", "shapes1.txt", "shapes2.txt", "shapes3.txt"));

    public interface ProgressListener {
        void onProgress(String message);
    }

    private GtfsZipImporter() {}

    public static boolean hasImportedFeed(Context context) {
        File files = context.getNoBackupFilesDir();
        File target = new File(files, DIRECTORY);
        File backup = new File(files, BACKUP);
        synchronized (GtfsZipImporter.class) {
            File marker = new File(target, "complete");
            if (marker.isFile()) return true;
            if (new File(backup, "complete").isFile()) {
                deleteTree(target);
                return backup.renameTo(target);
            }
            return false;
        }
    }

    public static void importZip(Context context, InputStream zipInput, ProgressListener listener)
            throws IOException {
        hasImportedFeed(context);
        File files = context.getNoBackupFilesDir();
        File staging = new File(files, STAGING);
        File target = new File(files, DIRECTORY);
        File backup = new File(files, BACKUP);
        deleteTree(staging);
        deleteTree(backup);
        if (!staging.mkdirs()) throw new IOException("Não foi possível preparar a importação.");

        try {
            File tables = new File(staging, "tables");
            if (!tables.mkdirs()) throw new IOException("Não foi possível preparar as tabelas.");
            extractTables(zipInput, tables);
            validateTables(tables);
            progress(listener, "Preparando linhas e trajetos…");
            Feed feed = readTrips(tables);
            Map<String, StopInfo> stops = readStops(new File(tables, "stops.txt"));
            Map<String, List<StopSequence>> stopsByTrip =
                    readStopLists(tables, feed, stops);
            writeShapes(tables, staging, feed, stopsByTrip, listener);
            writeStopLists(staging, feed, stopsByTrip);
            removeShapeSources(tables);
            writeIndex(staging, feed.index);
            if (!new File(staging, "complete").createNewFile()) {
                throw new IOException("Não foi possível registrar a conclusão da importação.");
            }
            if (target.exists() && !target.renameTo(backup)) {
                throw new IOException("Não foi possível preservar o GTFS atual.");
            }
            if (!staging.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target);
                throw new IOException("Não foi possível ativar o GTFS importado.");
            }
            deleteTree(backup);
            GtfsTransitStore.clearCache();
            progress(listener, "GTFS importado com sucesso.");
        } catch (IOException | RuntimeException error) {
            deleteTree(staging);
            if (!target.exists() && backup.exists()) backup.renameTo(target);
            throw error;
        }
    }

    private static void extractTables(InputStream input, File tables) throws IOException {
        Set<String> copied = new HashSet<>();
        long total = 0;
        byte[] buffer = new byte[16384];
        try (ZipInputStream zip = new ZipInputStream(input, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
                String base = name.substring(slash + 1);
                boolean keep = ALLOWED_FILES.contains(base);
                if (keep && !copied.add(base)) {
                    throw new IOException("O ZIP contém arquivo duplicado: " + base);
                }
                FileOutputStream stream = keep
                        ? new FileOutputStream(new File(tables, base)) : null;
                try {
                    int count;
                    while ((count = zip.read(buffer)) != -1) {
                        total += count;
                        if (total > MAX_UNCOMPRESSED_BYTES) {
                            throw new IOException("O GTFS excede o limite de importação de 160 MB.");
                        }
                        if (stream != null) stream.write(buffer, 0, count);
                    }
                } finally {
                    if (stream != null) stream.close();
                }
            }
        } catch (IllegalArgumentException error) {
            throw new IOException("O arquivo não é um ZIP GTFS válido.", error);
        }
    }

    private static void validateTables(File tables) throws IOException {
        String[] required = {"routes.txt", "trips.txt", "stops.txt", "stop_times.txt", "calendar.txt"};
        for (String file : required) {
            File table = new File(tables, file);
            if (!table.isFile() || table.length() == 0) {
                throw new IOException("GTFS incompleto: arquivo obrigatório ausente ou vazio (" + file + ").");
            }
        }
        boolean standardShapes = new File(tables, "shapes.txt").isFile();
        boolean legacyShapes = new File(tables, "shapes1.txt").isFile()
                && new File(tables, "shapes2.txt").isFile()
                && new File(tables, "shapes3.txt").isFile();
        if (!standardShapes && !legacyShapes) {
            throw new IOException("GTFS incompleto: informe shapes.txt ou shapes1.txt, shapes2.txt e shapes3.txt.");
        }
        for (String file : required) {
            try (CsvReader reader = new CsvReader(new FileInputStream(new File(tables, file)))) {
                Map<String, Integer> header = reader.header();
                if (header.isEmpty()) throw new IOException("Cabeçalho GTFS inválido em " + file + ".");
                if ("routes.txt".equals(file)) {
                    requireColumns(header, "route_id", "route_short_name", "route_long_name");
                } else if ("trips.txt".equals(file)) {
                    requireColumns(header, "route_id", "service_id", "trip_id", "trip_headsign",
                            "shape_id");
                } else if ("stops.txt".equals(file)) {
                    requireColumns(header, "stop_id", "stop_name", "stop_lat", "stop_lon");
                } else if ("stop_times.txt".equals(file)) {
                    requireColumns(header, "trip_id", "arrival_time", "departure_time", "stop_id",
                            "stop_sequence");
                } else {
                    requireColumns(header, "service_id", "monday", "tuesday", "wednesday",
                            "thursday", "friday", "saturday", "sunday");
                }
            }
        }
    }

    private static Feed readTrips(File tables) throws IOException {
        Feed feed = new Feed();
        try (CsvReader reader = new CsvReader(new FileInputStream(new File(tables, "trips.txt")))) {
            Map<String, Integer> header = reader.header();
            requireColumns(header, "route_id", "trip_id", "trip_headsign", "shape_id");
            List<String> row;
            while ((row = reader.next()) != null) {
                String routeId = value(row, header, "route_id");
                String tripId = value(row, header, "trip_id");
                String headsign = value(row, header, "trip_headsign");
                String direction = value(row, header, "direction_id");
                String shape = value(row, header, "shape_id");
                String key = routeId + '\u0000' + direction + '\u0000' + headsign + '\u0000' + shape;
                String representative = feed.representativeByPattern.get(key);
                if (representative == null) {
                    representative = tripId;
                    feed.representativeByPattern.put(key, tripId);
                    JSONArray entry = new JSONArray();
                    entry.put(headsign);
                    entry.put(shape);
                    entry.put(direction);
                    entry.put(tripId);
                    JSONArray entries = feed.index.optJSONArray(routeId);
                    if (entries == null) {
                        entries = new JSONArray();
                        try {
                            feed.index.put(routeId, entries);
                        } catch (org.json.JSONException error) {
                            throw new IOException("Não foi possível preparar o índice de linhas.", error);
                        }
                    }
                    entries.put(entry);
                    feed.tripIds.add(tripId);
                }
                if (!shape.isEmpty()) feed.shapeIds.add(shape);
            }
        }
        if (feed.index.length() == 0) throw new IOException("O GTFS não contém linhas ou viagens válidas.");
        return feed;
    }

    private static Map<String, StopInfo> readStops(File file) throws IOException {
        Map<String, StopInfo> stops = new HashMap<>();
        try (CsvReader reader = new CsvReader(new FileInputStream(file))) {
            Map<String, Integer> header = reader.header();
            requireColumns(header, "stop_id", "stop_name", "stop_lat", "stop_lon");
            List<String> row;
            while ((row = reader.next()) != null) {
                String id = value(row, header, "stop_id");
                String name = value(row, header, "stop_name");
                try {
                    double lat = Double.parseDouble(value(row, header, "stop_lat"));
                    double lon = Double.parseDouble(value(row, header, "stop_lon"));
                    if (lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180) {
                        stops.put(id, new StopInfo(name, lat, lon));
                    }
                } catch (NumberFormatException ignored) {
                    // Invalid coordinates are excluded from map stop lists.
                }
            }
        }
        return stops;
    }

    private static Map<String, List<StopSequence>> readStopLists(
            File tables, Feed feed, Map<String, StopInfo> stops)
            throws IOException {
        Map<String, List<StopSequence>> byTrip = new HashMap<>();
        try (CsvReader reader = new CsvReader(new FileInputStream(new File(tables, "stop_times.txt")))) {
            Map<String, Integer> header = reader.header();
            requireColumns(header, "trip_id", "stop_id", "stop_sequence");
            List<String> row;
            while ((row = reader.next()) != null) {
                String tripId = value(row, header, "trip_id");
                if (!feed.tripIds.contains(tripId)) continue;
                StopInfo stop = stops.get(value(row, header, "stop_id"));
                if (stop == null) continue;
                try {
                    int sequence = Integer.parseInt(value(row, header, "stop_sequence"));
                    byTrip.computeIfAbsent(tripId, ignored -> new ArrayList<>())
                            .add(new StopSequence(sequence, value(row, header, "stop_id"), stop));
                } catch (NumberFormatException ignored) {
                    // Malformed sequence values do not produce map markers.
                }
            }
        }
        return byTrip;
    }

    private static void writeStopLists(File outputRoot, Feed feed,
                                       Map<String, List<StopSequence>> byTrip) throws IOException {
        File output = new File(outputRoot, "stops_by_trip");
        if (!output.mkdirs()) throw new IOException("Não foi possível salvar as listas de paradas.");
        Set<String> tripIds = new HashSet<>(feed.tripIds);
        tripIds.addAll(byTrip.keySet());
        for (String trip : tripIds) {
            List<StopSequence> sequence = byTrip.getOrDefault(trip, Collections.emptyList());
            sequence.sort(Comparator.comparingInt(item -> item.sequence));
            JSONArray points = new JSONArray();
            Set<String> seen = new HashSet<>();
            for (StopSequence item : sequence) {
                if (!seen.add(item.id)) continue;
                JSONArray point = new JSONArray();
                point.put(item.id);
                point.put(item.stop.name);
                putNumber(point, item.stop.latitude);
                putNumber(point, item.stop.longitude);
                points.put(point);
            }
            writeGzipJson(new File(output, safeName(trip) + ".json.gz"), points);
        }
    }

    private static void writeShapes(File tables, File output, Feed feed,
                                    Map<String, List<StopSequence>> stopsByTrip,
                                    ProgressListener listener) throws IOException {
        File outputDir = new File(output, "shapes");
        if (!outputDir.mkdirs()) throw new IOException("Não foi possível preparar os trajetos.");
        List<File> files = new ArrayList<>();
        File standard = new File(tables, "shapes.txt");
        if (standard.isFile()) {
            files.add(standard);
        } else {
            files.add(new File(tables, "shapes1.txt"));
            files.add(new File(tables, "shapes2.txt"));
            files.add(new File(tables, "shapes3.txt"));
        }
        Set<String> written = new HashSet<>();
        String currentId = null;
        List<ShapePoint> points = new ArrayList<>();
        for (int fileIndex = 0; fileIndex < files.size(); fileIndex++) {
            File file = files.get(fileIndex);
            try (CsvReader reader = new CsvReader(new FileInputStream(file))) {
                Map<String, Integer> header;
                if (fileIndex > 0) {
                    header = reader.positionalHeader();
                } else {
                    header = reader.header();
                    requireColumns(header, "shape_id", "shape_pt_lat", "shape_pt_lon",
                            "shape_pt_sequence");
                }
                List<String> row;
                while ((row = reader.next()) != null) {
                    String shapeId = value(row, header, "shape_id");
                    if (currentId != null && !currentId.equals(shapeId)) {
                        writeShape(outputDir, feed, stopsByTrip, written, currentId, points);
                        points.clear();
                    }
                    currentId = shapeId;
                    if (!feed.shapeIds.contains(shapeId)) continue;
                    try {
                        points.add(new ShapePoint(Integer.parseInt(value(row, header, "shape_pt_sequence")),
                                Double.parseDouble(value(row, header, "shape_pt_lat")),
                                Double.parseDouble(value(row, header, "shape_pt_lon"))));
                    } catch (NumberFormatException ignored) {
                        // Skip malformed shape points.
                    }
                }
            }
            progress(listener, "Lendo trajetos (" + (fileIndex + 1) + "/" + files.size() + ")…");
        }
        if (currentId != null) writeShape(outputDir, feed, stopsByTrip, written, currentId, points);
        if (written.isEmpty()) throw new IOException("O GTFS não contém geometrias válidas.");
    }

    private static void removeShapeSources(File tables) throws IOException {
        String[] files = {"shapes.txt", "shapes1.txt", "shapes2.txt", "shapes3.txt"};
        for (String name : files) {
            File source = new File(tables, name);
            if (source.exists() && !source.delete()) {
                throw new IOException("Não foi possível concluir o armazenamento dos trajetos.");
            }
        }
    }

    private static void writeShape(File directory, Feed feed,
                                   Map<String, List<StopSequence>> stopsByTrip,
                                   Set<String> written, String id, List<ShapePoint> points)
            throws IOException {
        if (!feed.shapeIds.contains(id) || points.isEmpty() || !written.add(id)) return;
        points.sort(Comparator.comparingInt(point -> point.sequence));
        writeShapeJson(directory, id, points);

        List<String> routeIds = new ArrayList<>();
        java.util.Iterator<String> keys = feed.index.keys();
        while (keys.hasNext()) routeIds.add(keys.next());
        for (String routeId : routeIds) {
            JSONArray entries = feed.index.optJSONArray(routeId);
            if (entries == null) continue;
            JSONArray expanded = new JSONArray();
            for (int i = 0; i < entries.length(); i++) {
                JSONArray entry = entries.optJSONArray(i);
                if (entry == null || entry.length() < 4 || !id.equals(entry.optString(1))) {
                    expanded.put(entry);
                    continue;
                }
                List<StopSequence> tripStops = new ArrayList<>(stopsByTrip.getOrDefault(
                        entry.optString(3), Collections.emptyList()));
                tripStops.sort(Comparator.comparingInt(item -> item.sequence));
                int pivot = loopPivot(entry.optString(0), entry.optString(2), tripStops);
                if (pivot < 0 || points.size() < 3) {
                    expanded.put(entry);
                    continue;
                }
                StopInfo pivotStop = tripStops.get(pivot).stop;
                int shapePivot = 1;
                double nearestDistance = Double.MAX_VALUE;
                for (int pointIndex = 1; pointIndex < points.size() - 1; pointIndex++) {
                    ShapePoint point = points.get(pointIndex);
                    double latDiff = point.latitude - pivotStop.latitude;
                    double lonDiff = point.longitude - pivotStop.longitude;
                    double distance = latDiff * latDiff + lonDiff * lonDiff;
                    if (distance < nearestDistance) {
                        nearestDistance = distance;
                        shapePivot = pointIndex;
                    }
                }
                String direction = entry.optString(2);
                String reverseDirection = "0".equals(direction) ? "1" : "0";
                String tripId = entry.optString(3);
                String outboundTrip = tripId + "__direction_" + direction;
                String returnTrip = tripId + "__direction_" + reverseDirection;
                String outboundShape = id + "__" + outboundTrip;
                String returnShape = id + "__" + returnTrip;
                expanded.put(new JSONArray().put(entry.optString(0)).put(outboundShape)
                        .put(direction).put(outboundTrip));
                expanded.put(new JSONArray().put(tripStops.get(0).stop.name).put(returnShape)
                        .put(reverseDirection).put(returnTrip));
                stopsByTrip.put(outboundTrip,
                        new ArrayList<>(tripStops.subList(0, pivot + 1)));
                stopsByTrip.put(returnTrip,
                        new ArrayList<>(tripStops.subList(pivot, tripStops.size())));
                writeShapeJson(directory, outboundShape,
                        new ArrayList<>(points.subList(0, shapePivot + 1)));
                writeShapeJson(directory, returnShape,
                        new ArrayList<>(points.subList(shapePivot, points.size())));
            }
            try {
                feed.index.put(routeId, expanded);
            } catch (org.json.JSONException error) {
                throw new IOException("Não foi possível concluir o índice de trajetos.", error);
            }
        }
    }

    private static int loopPivot(String headsign, String direction,
                                 List<StopSequence> tripStops) {
        if (tripStops.size() < 3
                || !tripStops.get(0).id.equals(tripStops.get(tripStops.size() - 1).id)
                || !("0".equals(direction) || "1".equals(direction))) return -1;
        String normalizedHeadsign = normalizeName(headsign);
        for (int i = 1; i < tripStops.size() - 1; i++) {
            if (normalizedHeadsign.equals(normalizeName(tripStops.get(i).stop.name))) return i;
        }
        return -1;
    }

    private static String normalizeName(String value) {
        String normalized = Normalizer.normalize(value.toLowerCase(Locale.ROOT),
                Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return normalized.replaceAll("[^a-z0-9]", "").replace("terminal", "term");
    }

    private static void writeShapeJson(File directory, String id, List<ShapePoint> points)
            throws IOException {
        JSONArray json = new JSONArray();
        for (ShapePoint point : points) {
            JSONArray pair = new JSONArray();
            putNumber(pair, point.latitude);
            putNumber(pair, point.longitude);
            json.put(pair);
        }
        writeGzipJson(new File(directory, safeName(id) + ".json.gz"), json);
    }

    private static void putNumber(JSONArray array, double value) throws IOException {
        try {
            array.put(value);
        } catch (org.json.JSONException error) {
            throw new IOException("Não foi possível salvar coordenadas do GTFS.", error);
        }
    }

    private static void writeIndex(File output, JSONObject index) throws IOException {
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(new File(output, "index.json")), StandardCharsets.UTF_8))) {
            writer.write(index.toString());
        }
    }

    private static void writeGzipJson(File file, JSONArray json) throws IOException {
        try (GZIPOutputStream gzip = new GZIPOutputStream(new FileOutputStream(file))) {
            gzip.write(json.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    public static File importedFile(Context context, String relativePath) {
        return new File(new File(context.getNoBackupFilesDir(), DIRECTORY), relativePath);
    }

    public static String safeName(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format(java.util.Locale.ROOT, "%02x", item & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 indisponível.", impossible);
        }
    }

    private static void requireColumns(Map<String, Integer> header, String... columns)
            throws IOException {
        for (String column : columns) {
            if (!header.containsKey(column)) throw new IOException("Coluna obrigatória ausente no GTFS: " + column);
        }
    }

    private static String value(List<String> row, Map<String, Integer> header, String name) {
        Integer index = header.get(name);
        return index == null || index >= row.size() ? "" : row.get(index);
    }

    private static void progress(ProgressListener listener, String message) {
        if (listener != null) listener.onProgress(message);
    }

    private static void deleteTree(File file) {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        if (!file.delete()) file.deleteOnExit();
    }

    private static final class Feed {
        final JSONObject index = new JSONObject();
        final Map<String, String> representativeByPattern = new LinkedHashMap<>();
        final Set<String> tripIds = new HashSet<>();
        final Set<String> shapeIds = new HashSet<>();
    }

    private static final class StopInfo {
        final String name;
        final double latitude;
        final double longitude;

        StopInfo(String name, double latitude, double longitude) {
            this.name = name;
            this.latitude = latitude;
            this.longitude = longitude;
        }
    }

    private static final class StopSequence {
        final int sequence;
        final String id;
        final StopInfo stop;

        StopSequence(int sequence, String id, StopInfo stop) {
            this.sequence = sequence;
            this.id = id;
            this.stop = stop;
        }
    }

    private static final class ShapePoint {
        final int sequence;
        final double latitude;
        final double longitude;

        ShapePoint(int sequence, double latitude, double longitude) {
            this.sequence = sequence;
            this.latitude = latitude;
            this.longitude = longitude;
        }
    }

    private static final class CsvReader implements AutoCloseable {
        private final BufferedReader reader;
        private Map<String, Integer> header;

        CsvReader(InputStream input) {
            reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        }

        Map<String, Integer> header() throws IOException {
            if (header == null) {
                String line = reader.readLine();
                if (line == null) return Collections.emptyMap();
                List<String> names = parseRow(line.replace("\uFEFF", ""));
                header = new HashMap<>();
                for (int i = 0; i < names.size(); i++) header.put(names.get(i), i);
            }
            return header;
        }

        Map<String, Integer> positionalHeader() {
            header = new HashMap<>();
            header.put("shape_id", 0);
            header.put("shape_pt_lat", 1);
            header.put("shape_pt_lon", 2);
            header.put("shape_pt_sequence", 3);
            return header;
        }

        List<String> next() throws IOException {
            String line = reader.readLine();
            return line == null ? null : parseRow(line);
        }

        @Override public void close() throws IOException {
            reader.close();
        }

        private static List<String> parseRow(String line) {
            List<String> fields = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean quoted = false;
            for (int i = 0; i < line.length(); i++) {
                char character = line.charAt(i);
                if (character == '"') {
                    if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = !quoted;
                    }
                } else if (character == ',' && !quoted) {
                    fields.add(field.toString());
                    field.setLength(0);
                } else {
                    field.append(character);
                }
            }
            fields.add(field.toString());
            return fields;
        }
    }
}
