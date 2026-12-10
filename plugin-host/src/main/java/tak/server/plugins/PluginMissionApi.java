package tak.server.plugins;

import com.bbn.marti.maplayer.model.MapLayer;
import com.bbn.marti.remote.sync.MissionContent;
import com.bbn.marti.sync.model.Mission;

import java.util.Date;
import java.util.List;
import java.util.Set;

/** The server's missions, as plugins see them. */
public interface PluginMissionApi {
    List<Mission> getAllMissions(boolean passwordProtected, boolean defaultRole, String tool) throws Exception;

    Mission readMission(String name, boolean changes, boolean logs, Long secago, Date start, Date end) throws Exception;

    Mission createMission(
            String name,
            String creatorUid,
            String[] groupNames,
            String description,
            String chatRoom,
            String baseLayer,
            String bbox,
            List<String> boundingPolygon,
            String path,
            String classification,
            String tool,
            String password,
            String role,
            Long expiration,
            byte[] missionPackage)
            throws Exception;

    Mission createMission(
            String name,
            String creatorUid,
            String[] groupNames,
            String description,
            String chatRoom,
            String baseLayer,
            String bbox,
            List<String> boundingPolygon,
            String path,
            String classification,
            String tool,
            String password,
            String role,
            Long expiration,
            Boolean inviteOnly,
            byte[] missionPackage)
            throws Exception;

    Mission deleteMission(String name, String creatorUid, boolean deepDelete) throws Exception;

    Mission addMissionContent(String name, MissionContent content, String creatorUid) throws Exception;

    Mission removeMissionContent(String name, String hash, String uid, String creatorUid) throws Exception;

    Mission clearKeywords(String name, String creatorUid);

    Mission setKeywords(String name, List<String> keywords, String creatorUid);

    Mission removeKeyword(String name, String keyword, String creatorUid);

    void setParent(String childName, String parentName) throws Exception;

    void clearParent(String childName) throws Exception;

    Set<Mission> getChildren(String parentName) throws Exception;

    Mission getParent(String parentName) throws Exception;

    void addFeed(
            String missionName,
            String creatorUid,
            String dataFeedUid,
            String filterBbox,
            List<String> filterCotTypes,
            String filterCallsign);

    void removeFeed(String missionName, String feedUid, String creatorUid);

    MapLayer createMapLayer(String missionName, String creatorUid, MapLayer mapLayer) throws Exception;

    void deleteMapLayer(String missionName, String creatorUid, String uid) throws Exception;

    MapLayer updateMapLayer(String missionName, String creatorUid, MapLayer mapLayer) throws Exception;
}
