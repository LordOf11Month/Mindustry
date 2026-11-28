package mindustry.planner;

import arc.*;
import arc.files.*;
import arc.math.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.core.GameState.*;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.storage.CoreBlock.*;

import static mindustry.Vars.*;

/**
 * Term-project showcase: replays a factory plan made by the Python planner inside the real game.
 *
 * A plan (JSON, written by scripts/export_plan.py) holds a generated map and a timed list of builds
 * chosen by a policy (rule baseline or DQN) and laid out by the optimizer. This class
 *  - adds a "Factory Planner" button to the main menu,
 *  - builds the map from the plan and starts a game on it,
 *  - places every block at the game time the plan says (building is instant, as in the simulator),
 *  - compares the items the real game delivers to the core with the simulator's prediction and
 *    writes the comparison to <data dir>/planner/logs/<plan>.csv.
 *
 * Two small hooks live elsewhere in the source: the void rule in GenericCrafter and the time
 * scale in ClientLauncher.
 */
public class FactoryPlanner{
    /** Void rule of the project (PLAN.md 6.2): a crafter destroys items it cannot use instead of jamming the belt. */
    public static boolean voidRule = false;
    /** Game speed multiplier while a plan is replayed. */
    public static float timeScale = 1f;

    static final String[] itemNames = {"copper", "lead", "graphite", "sand", "coal", "titanium"};
    static final float[] itemWeights = {1f, 1f, 4f, 1f, 2f, 5f};

    static @Nullable Plan plan;
    static boolean wantVoid = true;
    static int nextStep;
    static float seconds;
    static int nextLog;
    static String lastBuild = "-";
    static StringBuilder csv = new StringBuilder();
    static boolean finished;
    /** Speed a newly started plan begins with (resetting the game returns the speed to 1). */
    static float startSpeed = 1f;

    static class Step{
        float time;
        String label;
        Seq<int[]> blocks = new Seq<>(); // {block id, x, y, rotation}
        float[] simDelivered = new float[itemNames.length];
        float simValue;
    }

    static class Plan{
        String name, policy;
        int width, height, coreX, coreY;
        float stepSeconds, horizon, totalValue;
        int[] floor, ore, wall;
        String[] floors, ores;
        Seq<ItemStack> loadout = new Seq<>();
        Seq<Step> steps = new Seq<>();
    }

    /** Called once from UI.init(), before the menu is built. */
    public static void init(){
        ui.menufrag.addButton("Factory Planner", Icon.hammer, FactoryPlanner::showDialog);
        Events.run(Trigger.update, FactoryPlanner::update);
        Events.on(StateChangeEvent.class, e -> {
            if(e.to == State.menu) stop();
        });
        //for demos and tests: java -Dplanner.autostart=<plan name> [-Dplanner.speed=8] -jar Mindustry.jar
        Events.on(ClientLoadEvent.class, e -> {
            String auto = System.getProperty("planner.autostart");
            if(auto == null) return;
            Fi file = planFiles().find(f -> f.nameWithoutExtension().equals(auto));
            if(file == null){
                Log.err("[planner] plan '@' not found", auto);
                return;
            }
            startSpeed = Strings.parseFloat(System.getProperty("planner.speed"), 1f);
            Core.app.post(() -> start(parse(file)));
        });
        ui.hudGroup.fill(t -> {
            t.name = "factory-planner";
            t.bottom().left().margin(8f);
            t.visible(() -> plan != null && state.isGame() && ui.hudfrag.shown);
            t.table(Styles.black6, p -> {
                p.margin(8f).defaults().left();
                p.label(FactoryPlanner::hudText).row();
                p.table(b -> {
                    b.defaults().size(48f, 32f).padRight(4f);
                    for(float s : new float[]{1f, 2f, 4f, 8f}){
                        b.button((int)s + "x", Styles.flatTogglet, () -> timeScale = s).checked(c -> timeScale == s);
                    }
                }).padTop(6f);
            });
        });
    }

    // region menu

    static Seq<Fi> planFiles(){
        Seq<Fi> out = new Seq<>();
        Fi index = Core.files.internal("planner/index.txt");
        if(index.exists()){
            for(String line : index.readString().split("\n")){
                if(!line.trim().isEmpty()) out.add(Core.files.internal("planner/" + line.trim() + ".json"));
            }
        }
        Fi external = dataDirectory.child("planner");
        external.mkdirs();
        out.addAll(external.findAll(f -> f.extEquals("json")));
        return out;
    }

    static void showDialog(){
        BaseDialog dialog = new BaseDialog("Factory Planner");
        dialog.cont.add("Replay a plan made by the Python planner (policy decides what/when, optimizer decides how).").wrap().width(520f).row();
        dialog.cont.check("Void rule: crafters destroy items they cannot use (no jams)", wantVoid, v -> wantVoid = v).left().padTop(8f).row();
        dialog.cont.pane(t -> {
            t.defaults().size(520f, 54f).padTop(6f);
            Seq<Fi> files = planFiles();
            if(files.isEmpty()){
                t.add("No plans found. Run scripts/export_plan.py, or put .json plans into\n" + dataDirectory.child("planner").absolutePath());
            }
            for(Fi file : files){
                t.button(file.nameWithoutExtension(), Styles.flatt, () -> {
                    dialog.hide();
                    try{
                        start(parse(file));
                    }catch(Throwable e){
                        Log.err(e);
                        ui.showException("Could not load plan " + file.name(), e);
                    }
                }).row();
            }
        }).maxHeight(420f).padTop(8f);
        dialog.addCloseButton();
        dialog.show();
    }

    // endregion
    // region loading

    static Plan parse(Fi file){
        JsonValue v = new JsonReader().parse(file.readString());
        Plan p = new Plan();
        p.name = v.getString("name");
        p.policy = v.getString("policy");
        p.width = v.getInt("width");
        p.height = v.getInt("height");
        p.stepSeconds = v.getFloat("step_seconds");
        p.horizon = v.getFloat("horizon");
        p.totalValue = v.getFloat("total_value");
        p.floors = v.get("floors").asStringArray();
        p.ores = v.get("ores").asStringArray();
        p.floor = v.get("floor").asIntArray();
        p.ore = v.get("ore").asIntArray();
        p.wall = v.get("wall").asIntArray();
        p.coreX = v.get("core").getInt("x");
        p.coreY = v.get("core").getInt("y");
        for(JsonValue it = v.get("start_inventory").child; it != null; it = it.next){
            p.loadout.add(new ItemStack(content.item(it.name), (int)it.asFloat()));
        }
        for(JsonValue s = v.get("steps").child; s != null; s = s.next){
            Step step = new Step();
            step.time = s.getFloat("t");
            step.label = s.getString("label");
            for(JsonValue b = s.get("blocks").child; b != null; b = b.next){
                Block block = content.block(b.getString("b"));
                if(block == null) throw new IllegalArgumentException("Unknown block: " + b.getString("b"));
                step.blocks.add(new int[]{block.id, b.getInt("x"), b.getInt("y"), b.getInt("r", 0)});
            }
            JsonValue sim = s.get("sim"), del = sim.get("delivered");
            for(int i = 0; i < itemNames.length; i++){
                step.simDelivered[i] = del.getFloat(itemNames[i], 0f);
            }
            step.simValue = sim.getFloat("value", 0f);
            p.steps.add(step);
        }
        return p;
    }

    static Block byName(String name, Block def){
        Block b = content.block(name);
        return b == null ? def : b;
    }

    static void start(Plan p){
        ui.loadAnd(() -> {
            logic.reset();

            Rules rules = new Rules();
            rules.waves = false;
            rules.canGameOver = false;
            rules.coreIncinerates = true; //a full core destroys items, as in the simulator
            rules.loadout = p.loadout;

            world.loadGenerator(p.width, p.height, tiles -> {
                for(int y = 0; y < p.height; y++){
                    for(int x = 0; x < p.width; x++){
                        int i = x + y * p.width;
                        Block floor = byName(p.floors[p.floor[i]], Blocks.stone);
                        Block ore = p.ore[i] == 0 ? Blocks.air : byName(p.ores[p.ore[i]], Blocks.air);
                        Block wall = p.wall[i] == 0 ? Blocks.air : Blocks.stoneWall;
                        tiles.set(x, y, new Tile(x, y, floor, ore, wall));
                    }
                }
                tiles.getn(p.coreX, p.coreY).setBlock(Blocks.coreShard, rules.defaultTeam);
            });

            state.rules = rules;
            state.rules.sector = null;
            state.rules.editor = false;
            Events.fire(new RulesLoadEvent(state.rules));
            logic.play();
            Events.fire(Trigger.newGame);

            Log.info("[planner] started plan @ (@ steps, @x@ map)", p.name, p.steps.size, p.width, p.height);
            plan = p;
            voidRule = wantVoid;
            timeScale = startSpeed;
            nextStep = 0;
            nextLog = 1;
            seconds = 0f;
            finished = false;
            lastBuild = "-";
            csv.setLength(0);
            csv.append("seconds");
            for(String n : itemNames) csv.append(",game_").append(n).append(",sim_").append(n);
            csv.append(",game_value,sim_value\n");
        });
    }

    static void stop(){
        plan = null;
        voidRule = false;
        timeScale = 1f;
    }

    // endregion
    // region replay

    static void update(){
        if(plan == null || finished || !state.isGame() || state.isPaused()) return;
        seconds += Time.delta / 60f;

        while(nextStep < plan.steps.size && plan.steps.get(nextStep).time <= seconds){
            apply(plan.steps.get(nextStep++));
        }

        //at the end of every decision step, compare with the simulator
        while(nextLog <= plan.steps.size && nextLog * plan.stepSeconds <= seconds){
            logRow(nextLog++);
        }

        if(seconds >= plan.horizon){
            finish();
        }
    }

    static void apply(Step step){
        if(step.blocks.isEmpty()) return;
        Team team = state.rules.defaultTeam;
        for(int[] b : step.blocks){
            Block block = content.block(b[0]);
            Tile tile = world.tile(b[1], b[2]);
            if(tile == null) continue;
            tile.setBlock(block, team, b[3]);
            Fx.placeBlock.at(tile.drawx(), tile.drawy(), block.size);
        }
        lastBuild = step.label + " (" + step.blocks.size + " blocks)";
    }

    static int delivered(int item){
        return state.stats.coreItemCount.get(content.item(itemNames[item]), 0);
    }

    static float gameValue(){
        float sum = 0f;
        for(int i = 0; i < itemNames.length; i++) sum += itemWeights[i] * delivered(i);
        return sum;
    }

    static void logRow(int stepsDone){
        Step sim = plan.steps.get(stepsDone - 1);
        csv.append(Strings.fixed(stepsDone * plan.stepSeconds, 0));
        for(int i = 0; i < itemNames.length; i++){
            csv.append(',').append(delivered(i)).append(',').append(Strings.fixed(sim.simDelivered[i], 1));
        }
        csv.append(',').append(Strings.fixed(gameValue(), 0)).append(',').append(Strings.fixed(sim.simValue, 0)).append('\n');
        //written after every row, so a replay that is closed early still leaves its data
        dataDirectory.child("planner").child("logs").child(plan.name + ".csv").writeString(csv.toString());
        if(stepsDone % 4 == 0){
            Log.info("[planner] t=@s game value @ / simulator @", (int)(stepsDone * plan.stepSeconds), (int)gameValue(), (int)sim.simValue);
        }
    }

    static void finish(){
        finished = true;
        timeScale = 1f;
        Fi out = dataDirectory.child("planner").child("logs").child(plan.name + ".csv");
        out.writeString(csv.toString());
        float game = gameValue(), sim = plan.totalValue;
        Log.info("[planner] @ finished: game value @, simulator value @, log @", plan.name, game, sim, out.absolutePath());
        if(System.getProperty("planner.exit") != null) Core.app.exit();
        state.set(State.paused);
        ui.showInfo("Plan [accent]" + plan.name + "[] finished.\n\n"
            + "Value delivered in the game: [accent]" + Strings.fixed(game, 0) + "[]\n"
            + "Value predicted by the simulator: [accent]" + Strings.fixed(sim, 0) + "[]\n"
            + "Game / simulator: [accent]" + Strings.fixed(sim <= 0f ? 0f : game / sim * 100f, 1) + "%[]\n\n"
            + "Log written to\n" + out.absolutePath());
    }

    static Step simNow(){
        //last finished decision step of the simulator
        int i = Mathf.clamp((int)(seconds / plan.stepSeconds) - 1, -1, plan.steps.size - 1);
        return i < 0 ? null : plan.steps.get(i);
    }

    static String hudText(){
        if(plan == null) return "";
        StringBuilder s = new StringBuilder();
        int sec = (int)seconds, total = (int)plan.horizon;
        s.append("[accent]").append(plan.name).append("[]  policy: ").append(plan.policy).append('\n');
        s.append("time ").append(sec / 60).append(':').append(sec % 60 < 10 ? "0" : "").append(sec % 60)
        .append(" / ").append(total / 60).append(":00   void rule ").append(voidRule ? "on" : "off").append('\n');
        s.append("last build: ").append(lastBuild).append('\n');
        Step sim = simNow();
        s.append("[lightgray]delivered to core, game / simulator[]\n");
        for(int i = 0; i < itemNames.length; i++){
            int g = delivered(i);
            float m = sim == null ? 0f : sim.simDelivered[i];
            if(g == 0 && m == 0f) continue;
            s.append(content.item(itemNames[i]).emoji()).append(' ').append(g).append(" / ").append((int)m).append('\n');
        }
        s.append("value ").append((int)gameValue()).append(" / ").append(sim == null ? 0 : (int)sim.simValue);
        return s.toString();
    }

    // endregion
}
