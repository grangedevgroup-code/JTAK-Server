package tak.server.plugins;

import com.bbn.marti.sync.Metadata;

import java.io.InputStream;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;

/** The server's file store, as plugins see it. */
public interface PluginFileApi {
    Metadata newFile(Metadata metadata, InputStream inputStream) throws Exception;

    List<Metadata> getMetadataByHash(String hash) throws Exception;

    boolean updateMetadata(String hash, String metadataField, String metadataValue) throws Exception;

    void deleteFile(String hash) throws Exception;

    SortedMap<String, List<Metadata>> search(
            Double minimumAltitude,
            Double maximumAltitude,
            Map<Metadata.Field, String> metadataConstraints,
            Double[] latitudes,
            Double[] longitudes,
            Timestamp minimumTime,
            Timestamp maximumTime,
            Boolean latestOnly,
            String missionName,
            String tool)
            throws Exception;

    InputStream readFileContent(String hash) throws Exception;
}
