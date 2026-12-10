package com.bbn.security.web;

import java.io.Serializable;
import java.util.*;

/** The MartiValidatorConstants model with the public API plugins compile against. */
public class MartiValidatorConstants  {

    public MartiValidatorConstants() {
    }


    public static enum Regex {
        CertCommonName,
        Coordinates,
        ConfigAttribute,
        CotType,
        Double,
        DirectoryName,
        Hexidecimal,
        KmlGeometry,
        MartiSafeString,
        MartiSafeStringWithQuestion,
        NonNegativeInteger,
        URL,
        SafeString,
        RestrictedRegex,
        SupportedProtocol,
        Timestamp,
        WordList,
        XmlBlackList,
        XmlBlackListWordOnly,
        XpathBlackList,
        VideoURL,
        Filename,
        PreventDirectoryTraversal
    }
}
