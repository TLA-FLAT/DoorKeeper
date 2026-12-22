/* 
 * Copyright (C) 2015-2017 The Language Archive
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package nl.mpi.tla.flat.deposit.util;

import java.net.URI;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static nl.mpi.tla.flat.deposit.sip.cmdi.CMD.CMD_NS;
import static nl.mpi.tla.flat.deposit.sip.cmdi.CMD.LAT_NS;

/**
 *
 * @author menzowi
 */
public class Global {
    public static final String HANDLE_BASE = "https://hdl.handle.net/";
    final static protected SimpleDateFormat ASOF = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS");
    final static private Pattern TIMESTAMP = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?Z?");
    final static public Map<String,String> NAMESPACES = new LinkedHashMap<>();
    
    static {
        NAMESPACES.put("cmd", CMD_NS);
        NAMESPACES.put("dc", "http://purl.org/dc/elements/1.1/");
        NAMESPACES.put("fedora", "http://fedora.info/definitions/v4/repository#");
        NAMESPACES.put("fits", "http://hul.harvard.edu/ois/xml/ns/fits/fits_output");
        NAMESPACES.put("flat", "java:nl.mpi.tla.flat");
        NAMESPACES.put("foxml", "info:fedora/fedora-system:def/foxml#");
        NAMESPACES.put("lat", LAT_NS);
        NAMESPACES.put("ldp", "http://www.w3.org/ns/ldp#");
        NAMESPACES.put("model", "info:fedora/fedora-system:def/model#");
        NAMESPACES.put("oai", "http://www.openarchives.org/OAI/2.0/");
        NAMESPACES.put("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        NAMESPACES.put("relsext", "info:fedora/fedora-system:def/relations-external#");
        NAMESPACES.put("onto-relsext", "http://islandora.ca/ontology/relsext#");
        NAMESPACES.put("sx", "java:nl.mpi.tla.saxon");
        NAMESPACES.put("srx", "http://www.w3.org/2005/sparql-results#");
        NAMESPACES.put("view", "info:fedora/fedora-system:def/view#");        
        NAMESPACES.put("xs", "http://www.w3.org/2001/XMLSchema");
        NAMESPACES.put("xsi", "http://www.w3.org/2001/XMLSchema-instance");
        NAMESPACES.put("ldp", "http://www.w3.org/ns/ldp#");
    };
    
    static public String asOfDateTime(Date date) {
        synchronized (ASOF) {
            return ASOF.format(date)+"Z";
        }
    }

    static public Date asOfDateTime(String date) throws ParseException {
        // Fedora reports 0 to 9 fraction digits, but SimpleDateFormat reads any
        // number of them as milliseconds: so bring the fraction to exactly 3 digits.
        Matcher parts = TIMESTAMP.matcher(date);
        if (parts.matches()) {
            String fraction = parts.group(2) == null ? "" : parts.group(2);
            date = parts.group(1)+"."+(fraction+"000").substring(0,3);
        }
        synchronized (ASOF) {
            return ASOF.parse(date);
        }
    }

    /** Return a Handle PID as its canonical, dereferenceable HTTPS URL. */
    public static URI asHandleURL(URI pid) {
        String value = pid.toString();
        if (value.startsWith("hdl:"))
            return URI.create(HANDLE_BASE + value.substring("hdl:".length()));
        if (value.matches("http(s)?://hdl\\.handle\\.net/.*"))
            return URI.create(HANDLE_BASE + value.replaceFirst("^http(s)?://hdl\\.handle\\.net/", ""));
        throw new IllegalArgumentException("The URI[" + pid + "] isn't a valid Handle PID!");
    }
}
