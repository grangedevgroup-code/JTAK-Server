package tak.server.plugins;

import com.bbn.marti.sync.Metadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/** Calls a plugin gets when clients use its REST data endpoints or upload files. */
public interface PluginDataApi {
    Logger logger = LoggerFactory.getLogger(PluginDataApi.class);

    default void onSubmitData(Map<String, String> allRequestParams, String data, String contentType) {
        logger.debug("{} does not handle submitted data", getClass().getName());
    }

    default PluginResponse onSubmitDataWithResult(
            Map<String, String> allRequestParams, String data, String contentType) {
        onSubmitData(allRequestParams, data, contentType);
        return new PluginResponse();
    }

    default void onUpdateData(Map<String, String> allRequestParams, String data, String contentType) {
        logger.debug("{} does not handle updated data", getClass().getName());
    }

    default PluginResponse onRequestData(Map<String, String> allRequestParams, String accept) {
        return new PluginResponse();
    }

    default void onDeleteData(Map<String, String> allRequestParams, String contentType) {
        logger.debug("{} does not handle deletes", getClass().getName());
    }

    default void onFileUploadEvent(Metadata metadata) {
        logger.debug("{} does not handle file uploads", getClass().getName());
    }
}
