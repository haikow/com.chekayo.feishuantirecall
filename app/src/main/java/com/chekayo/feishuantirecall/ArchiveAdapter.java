package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.DataViews.*;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ArchiveAdapter extends BaseAdapter {
    static final class ProfileRow {
        final String uid;
        final String kind;
        final String displayText;
        final String haystack;
        final JSONObject profile;
        final JSONObject resignedEntry;
        final List<ProfileDepartmentPaths.Segment> department;

        ProfileRow(String uid, String kind, String displayText, String haystack, JSONObject profile,
                   JSONObject resignedEntry, List<ProfileDepartmentPaths.Segment> department) {
            this.uid = uid;
            this.kind = kind;
            this.displayText = displayText;
            this.haystack = haystack;
            this.profile = profile;
            this.resignedEntry = resignedEntry;
            this.department = department;
        }
    }

    static final class DepartmentGroup {
        final String key;
        final String label;
        final Map<String, DepartmentGroup> children = new LinkedHashMap<>();
        final List<ProfileRow> people = new ArrayList<>();
        int count;

        DepartmentGroup(String key, String label) {
            this.key = key;
            this.label = label;
        }

        void add(ProfileRow person) {
            DepartmentGroup group = this;
            for (ProfileDepartmentPaths.Segment segment : person.department) {
                DepartmentGroup child = group.children.get(segment.key);
                if (child == null) {
                    String childKey = group.key + segment.key.length() + ":" + segment.key;
                    child = new DepartmentGroup(childKey, segment.label);
                    group.children.put(segment.key, child);
                }
                child.count++;
                group = child;
            }
            group.people.add(person);
        }
    }

    static final class ProfileListItem {
        final DepartmentGroup group;
        final ProfileRow person;
        final int depth;
        final boolean expanded;

        ProfileListItem(DepartmentGroup group, ProfileRow person, int depth, boolean expanded) {
            this.group = group;
            this.person = person;
            this.depth = depth;
            this.expanded = expanded;
        }
    }

    private final Context ctx;
    private final Map<String, Boolean> expansion = new HashMap<>();
    private final List<ProfileListItem> items = new ArrayList<>();
    private DepartmentGroup root;
    private List<ProfileRow> rows = Collections.emptyList();
    private boolean searching;
    private boolean grouped = true;

    ArchiveAdapter(Context ctx) { this.ctx = ctx; }

    void setItems(List<ProfileRow> next, boolean searchActive) {
        rows = next;
        searching = searchActive;
        rebuild();
    }

    void setGrouped(boolean value) {
        if (grouped == value) return;
        grouped = value;
        rebuild();
    }

    private void rebuild() {
        if (grouped) {
            root = new DepartmentGroup("", "");
            for (ProfileRow person : rows) root.add(person);
        } else {
            root = null;
        }
        render();
    }

    void reset() {
        expansion.clear();
        setItems(Collections.<ProfileRow>emptyList(), false);
    }

    void toggle(ProfileListItem item) {
        if (searching) return;
        expansion.put(item.group.key, !item.expanded);
        render();
    }

    private void render() {
        items.clear();
        if (grouped) append(root, 0);
        else for (ProfileRow person : rows) items.add(new ProfileListItem(null, person, 0, false));
        notifyDataSetChanged();
    }

    private void append(DepartmentGroup parent, int depth) {
        List<DepartmentGroup> groups = new ArrayList<>(parent.children.values());
        Collections.sort(groups, new Comparator<DepartmentGroup>() {
            @Override public int compare(DepartmentGroup left, DepartmentGroup right) {
                int cmp = left.label.compareTo(right.label);
                return cmp != 0 ? cmp : left.key.compareTo(right.key);
            }
        });
        for (DepartmentGroup group : groups) {
            Boolean saved = expansion.get(group.key);
            boolean expanded = searching || (saved == null ? depth == 0 : saved);
            items.add(new ProfileListItem(group, null, depth, expanded));
            if (expanded) append(group, depth + 1);
        }
        for (ProfileRow person : parent.people) items.add(new ProfileListItem(null, person, depth, false));
    }

    @Override public int getCount() { return items.size(); }
    @Override public ProfileListItem getItem(int position) { return items.get(position); }
    @Override public long getItemId(int position) { return position; }

    @Override public View getView(int position, View convertView, ViewGroup parent) {
        TextView text = convertView == null ? new TextView(ctx) : (TextView) convertView;
        ProfileListItem item = items.get(position);
        int padding = Ui.dp(ctx, 4 + Math.min(item.depth, 6) * 14);
        text.setPaddingRelative(padding, Ui.dp(ctx, 10), Ui.dp(ctx, 4), Ui.dp(ctx, 10));
        text.setTextSize(14);
        if (item.group != null) {
            String arrow = searching ? "" : item.expanded ? "▾ " : "▸ ";
            text.setText(arrow + item.group.label + "（" + item.group.count + " 人）");
            text.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            text.setTextColor(Ui.titleColor(ctx));
        } else {
            text.setText(item.person.displayText);
            text.setTypeface(android.graphics.Typeface.DEFAULT);
            text.setTextColor(item.person.resignedEntry == null && KIND_RESIGNED.equals(item.person.kind)
                    ? (Ui.isNight(ctx) ? 0xFFE8A0A0 : 0xFFC06060) : Ui.titleColor(ctx));
        }
        return text;
    }
}
