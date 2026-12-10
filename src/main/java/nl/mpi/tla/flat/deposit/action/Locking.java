/* 
 * Copyright (C) 2017 The Language Archive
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
package nl.mpi.tla.flat.deposit.action;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmSequenceIterator;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Collection;
import org.slf4j.LoggerFactory;

/**
 *
 * @author menzowi
 */
public class Locking extends AbstractAction {
    
    private static final org.slf4j.Logger logger = LoggerFactory.getLogger(Locking.class.getName());
    
    private static final String MEMO = "nl.mpi.tla.flat.deposit.action.Locking.LOCKED";
    private static final String FILE_MEMO = "nl.mpi.tla.flat.deposit.action.Locking.FILE_LOCKED";
    
    private static final Map<String,LockEntry> locks = new ConcurrentHashMap<>();

    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int users; // Owners and waiters, updated only inside compute for this key.
    }

    static int registeredLockCount() {
        return locks.size();
    }
    
    @Override
    public boolean perform(Context context) throws DepositException {
        // Keep the same sets: cleanup callbacks must see locks acquired by every
        // Locking action in this context, including acquisitions after unlock.
        Set<String> locked = ownedSet(context, MEMO, String.class);
        Set<OwnedFileLock> fileLocks = ownedSet(context, FILE_MEMO, OwnedFileLock.class);
        if (!context.hasInMemory(MEMO + ".cleanup")) {
            context.registerCleanup(() -> {
                releaseFiles(fileLocks);
                releaseAll(locked);
            });
            context.putInMemory(MEMO + ".cleanup", Boolean.TRUE);
        }
        final String lockDir = getParameter("lockDir", "");
        String mode = this.getParameter("mode", "lock");
        if (mode.equals("lock")) {
            Set<String> keys = new TreeSet<>();
            if (params.containsKey("key")) {
                for (XdmItem key : params.get("key")) keys.add(key.getStringValue());
            } else {
                for (XdmSequenceIterator<XdmItem> iter=(params.containsKey("what")?params.get("what"):new XdmAtomicValue("sip")).iterator();iter.hasNext();) {
                    String what = iter.next().getStringValue();
                    if (what.equals("sip")) {
                        keys.add(context.getSIP().getFID(true).toString());
                    } else if (what.contains("collections")) {
                        for (Collection col : context.getSIP().getCollections(!what.contains("parent")))
                            keys.add(col.getFID(true).toString());
                    } else {
                        keys.add(what);
                    }
                }
            }
            // One stable order avoids deadlocks within a multi-key acquisition.
            // Workflows acquiring in several actions must maintain that order too.
            for (String key : keys) {
                if (!locked.contains(key)) {
                    // Reserve before waiting so the last owner cannot retire our lock.
                    LockEntry entry = locks.compute(key, (k, current) -> {
                        if (current == null) current = new LockEntry();
                        current.users++;
                        return current;
                    });
                    logger.debug("Waiting for lock key[{}]", key);
                    entry.lock.lock();
                    locked.add(key);
                }
                acquireFileLock(lockDir, key, fileLocks);
                logger.debug("Acquired lock key[{}]", key);
            }
            return true;
        }
        if (mode.equals("unlock")) {
            releaseFiles(fileLocks);
            releaseAll(locked);
            return true;
        }
        logger.error("Unknown locking mode["+mode+"]!");
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T> Set<T> ownedSet(Context context, String key, Class<T> type) throws DepositException {
        if (!context.hasInMemory(key))
            context.putInMemory(key, new HashSet<T>());
        Object stored = context.getFromMemory(key);
        if (!(stored instanceof Set<?> entries) || entries.stream().anyMatch(entry -> !type.isInstance(entry)))
            throw new DepositException("Invalid lock state in context memory: " + key);
        return (Set<T>) stored;
    }

    private static void releaseAll(Set<String> locked) {
        for (String key : locked) {
            LockEntry entry = locks.get(key);
            entry.lock.unlock();
            locks.compute(key, (k, current) -> --current.users == 0 ? null : current);
            logger.debug("Unlocked key[{}]", key);
        }
        locked.clear();
    }

    /**
     * Supplying lockDir enables host/container-wide locking through a shared
     * filesystem. Without it the historic in-JVM lock is retained for
     * compatibility; production workflows should always configure lockDir.
     */
    private static void acquireFileLock(final String lockDir, final String key, final Set<OwnedFileLock> held)
            throws DepositException {
        if (lockDir == null || lockDir.isBlank() || held.stream().anyMatch(lock -> lock.key().equals(key)))
            return;
        try {
            final Path directory = Path.of(lockDir);
            Files.createDirectories(directory);
            final String name = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
            final FileChannel channel = FileChannel.open(directory.resolve(name + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                held.add(new OwnedFileLock(key, channel, channel.lock()));
            } catch (Exception ex) {
                channel.close();
                throw ex;
            }
        } catch (Exception ex) {
            throw new DepositException("Couldn't acquire shared lock for " + key, ex);
        }
    }

    private static void releaseFiles(final Set<OwnedFileLock> held) {
        for (OwnedFileLock lock : new HashSet<>(held)) {
            try {
                try {
                    lock.lock().release();
                } finally {
                    lock.channel().close();
                }
            } catch (Exception ex) {
                logger.error("Couldn't release shared lock for {}", lock.key(), ex);
            }
        }
        held.clear();
    }

    private record OwnedFileLock(String key, FileChannel channel, FileLock lock) { }
        
}
