// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.time.Instant;
import java.util.*;
import com.sun.jna.platform.win32.COM.WbemcliUtil.WmiQuery;
import com.sun.jna.platform.win32.Ole32;

/** Local process evidence only. Never retain arguments, credentials or executable paths. */
public final class InfobaseSessions {
    private InfobaseSessions() {}
    private enum Column { PROCESSID, NAME, COMMANDLINE, PARENTPROCESSID, CREATIONDATE }
    record Session(long pid, String name, String target, boolean agent, boolean child) {}

    public static Map<String,Object> inspect(String connection, boolean connected) {
        String target = null;
        List<Session> rows = new ArrayList<>();
        boolean complete = false;
        try {
            if (connection != null && connection.matches("(?is)\\s*File\\s*=\\s*\"[^\"]+\"\\s*(;.*)?")) {
                if (!absoluteFiles(connection)) return report(null,connected,rows,false);
                target = ClientBindingVerifier.targetHash(connection);
                if (System.getProperty("os.name","").startsWith("Windows")) complete = query(rows);
            }
        } catch (Exception | LinkageError unavailable) {
            // No raw WMI errors in the tool response.
        }
        return report(target, connected, rows, complete);
    }

    private static boolean query(List<Session> rows) throws Exception {
        var ole = Ole32.INSTANCE;
        int hr = ole.CoInitializeEx(com.sun.jna.Pointer.NULL,0).intValue();
        if (hr < 0 && hr != 0x80010106) return false;
        try {
            var q = new WmiQuery<Column>("Win32_Process WHERE Name='1cv8.exe' OR Name='1cv8c.exe' OR Name='1cv8s.exe'", Column.class);
            var result = q.execute(5000);
            boolean complete = true;
            for (int i=0; i<result.getResultCount(); i++) {
                try {
                    long pid = ((Number)result.getValue(Column.PROCESSID,i)).longValue();
                    String name = ((String)result.getValue(Column.NAME,i)).toLowerCase(Locale.ROOT);
                    var args = ClientBindingVerifier.windowsArgv((String)result.getValue(Column.COMMANDLINE,i));
                    long parent = ((Number)result.getValue(Column.PARENTPROCESSID,i)).longValue();
                    boolean owned = parent == ProcessHandle.current().pid() &&
                            afterStart((String)result.getValue(Column.CREATIONDATE,i),ProcessHandle.current().info().startInstant().orElseThrow());
                    rows.add(parse(pid,name,args,owned));
                } catch (RuntimeException missingEvidence) {
                    complete = false;
                }
            }
            return complete;
        } finally { if (hr >= 0) ole.CoUninitialize(); }
    }

    static boolean afterStart(String stamp, Instant start) {
        if (stamp == null || !stamp.matches("[0-9]{14}\\.[0-9]{6}[+-][0-9]{3}")) return false;
        int minutes = Integer.parseInt(stamp.substring(21));
        return java.time.LocalDateTime.parse(stamp.substring(0,21),
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss.SSSSSS"))
                .toInstant(java.time.ZoneOffset.ofTotalSeconds(minutes*60)).isAfter(start);
    }

    // A foreign process may have a different working directory, even on the same drive.
    private static boolean absoluteFiles(String connection) {
        var files = java.util.regex.Pattern.compile("(?i)(?:^|;)\\s*File\\s*=\\s*\"([^\"]+)\"").matcher(connection);
        while (files.find()) if (!java.nio.file.Path.of(files.group(1)).isAbsolute()) return false;
        return true;
    }

    static Session parse(long pid, String name, List<String> args, boolean child) {
        boolean designer = name.equals("1cv8.exe") && !args.isEmpty() && args.get(0).equalsIgnoreCase("DESIGNER");
        boolean agent = false;
        var targets = new ArrayList<String>();
        for (int i=0; i<args.size(); i++) {
            String arg=args.get(i), key=arg.toLowerCase(Locale.ROOT);
            if (designer && key.equals("/agentmode")) agent = true;
            if (Set.of("/p","/n","/c","/out","/i","/l","/vl","/z").contains(key)) { i++; continue; }
            if (Set.of("/f","/s","/ibconnectionstring").contains(key)) {
                targets.add(arg);
                String value = args.get(++i);
                if (key.equals("/f") && !java.nio.file.Path.of(value).isAbsolute()
                        || key.equals("/ibconnectionstring") && !absoluteFiles(value))
                    return new Session(pid,name,null,agent,child);
                targets.add(value);
            } else if (key.startsWith("/ibconnectionstring") || key.startsWith("/f") && arg.length()>2
                    && java.nio.file.Path.of(arg.substring(2)).isAbsolute() || key.startsWith("/s") && arg.contains("\\")) {
                if (key.startsWith("/ibconnectionstring") && !absoluteFiles(arg.substring("/ibconnectionstring".length())))
                    return new Session(pid,name,null,agent,child);
                targets.add(arg);
            }
        }
        return new Session(pid,name,ClientBindingVerifier.processTarget(targets),agent,child);
    }

    static Map<String,Object> report(String target, boolean connected, List<Session> rows, boolean complete) {
        var active = new ArrayList<Map<String,Object>>();
        var blockers = new ArrayList<Long>();
        var owned = new ArrayList<Long>();
        long candidates = rows.stream().filter(row -> row.agent && row.child && row.target != null && row.target.equals(target)).count();
        for (var row : rows) {
            if (row.target == null) { complete = false; continue; }
            if (!row.target.equals(target)) continue;
            boolean own = row.agent && row.child && connected && candidates == 1;
            if (own) owned.add(row.pid); else blockers.add(row.pid);
            active.add(Map.of("pid",row.pid,"process",row.name,"designer_agent",row.agent,
                    "owned_by_edt",own,"blocking",!own));
        }
        boolean ready = complete && target != null && blockers.isEmpty() && (!connected || !owned.isEmpty());
        return Map.of("session_scope","local_windows_file_processes","active_sessions",active,
                "owned_designer_agent",owned,"blocking_sessions",blockers,
                "session_evidence_complete",complete && target != null && (!connected || !owned.isEmpty()),
                "incremental_update_ready",ready);
    }
}
