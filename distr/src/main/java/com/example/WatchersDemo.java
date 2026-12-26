package com.example;

import org.apache.zookeeper.KeeperException;
import org.apache.zookeeper.WatchedEvent;
import org.apache.zookeeper.Watcher;
import org.apache.zookeeper.ZooKeeper;
import org.apache.zookeeper.data.Stat;

import java.io.IOException;
import java.util.List;

public class WatchersDemo implements Watcher {
    // [SAME AS BEFORE] Connection config & ZooKeeper client handle
    private static final String ZOOKEEPER_ADDRESS = "localhost:2181";
    private static final int SESSION_TIMEOUT = 3000;
    private ZooKeeper zooKeeper;

    // [NEW] Target ZNode path to watch in this demo
    private static final String TARGET_ZNODE = "/target_znode";

    // [SAME AS BEFORE] Opens ZooKeeper session (spawns SendThread + EventThread)
    public void connectToZookeeper() throws IOException {
        this.zooKeeper = new ZooKeeper(ZOOKEEPER_ADDRESS, SESSION_TIMEOUT, this);
    }

    // [SAME AS BEFORE] Parks main thread at 0% CPU until notifyAll() wakes it
    public void run() throws InterruptedException {
        synchronized (zooKeeper) {
            zooKeeper.wait();
        }
    }

    // [SAME AS BEFORE] Closes ZooKeeper session & background threads
    public void close() throws InterruptedException {
        this.zooKeeper.close();
    }

    // [NEW] Checks existence and registers one-time watches for data + children
    public void watchTargetZnode() throws KeeperException, InterruptedException {
        Stat stat = zooKeeper.exists(TARGET_ZNODE, this);
        if (stat == null) {
            return;
        }

        byte[] data = zooKeeper.getData(TARGET_ZNODE, this, stat);
        List<String> children = zooKeeper.getChildren(TARGET_ZNODE, this);

        System.out.println("Data : " + new String(data) + ", children : " + children);
    }

    @Override
    public void process(WatchedEvent event) {
        switch (event.getType()) {
            case None: // [SAME AS BEFORE]
                if (event.getState() == Event.KeeperState.SyncConnected) {
                    System.out.println("Connected to ZooKeeper");
                } else {
                    synchronized (zooKeeper) {
                        System.out.println("Disconnected from ZooKeeper");
                        zooKeeper.notifyAll();
                    }
                }
                break;
            case NodeDeleted: // [NEW]
                System.out.println(TARGET_ZNODE + " deleted");
                break;
            case NodeCreated: // [NEW]
                System.out.println(TARGET_ZNODE + " created");
                break;
            case NodeDataChanged: // [NEW]
                System.out.println(TARGET_ZNODE + " data changed");
                break;
            case NodeChildrenChanged: // [NEW]
                System.out.println(TARGET_ZNODE + " children changed");
                break;
        }

        // [NEW] Refresh printed state & re-arm one-time watches
        try {
            watchTargetZnode();
        } catch (KeeperException | InterruptedException ignored) {
        }
    }
        public static void main(String[] args) throws IOException, InterruptedException, KeeperException {
        WatchersDemo demo = new WatchersDemo();
        demo.connectToZookeeper();
        demo.watchTargetZnode();
        demo.run();
        demo.close();
    }
}