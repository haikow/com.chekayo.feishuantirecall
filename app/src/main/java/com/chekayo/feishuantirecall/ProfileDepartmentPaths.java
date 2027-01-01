package com.chekayo.feishuantirecall;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按企业和部门 ID 构建档案分组。旧档案可使用已保存的部门路径。 */
final class ProfileDepartmentPaths {
    static final class Segment {
        final String key;
        final String label;

        Segment(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    private final Map<String, JSONObject> departmentsByTenant;
    private final Map<String, Directory> directories = new HashMap<>();

    ProfileDepartmentPaths(Map<String, JSONObject> departmentsByTenant) {
        this.departmentsByTenant = departmentsByTenant;
    }

    List<Segment> forProfile(JSONObject profile) {
        return forRecord(profile, text(profile, "tenant_id"), text(profile, "company"));
    }

    List<Segment> forResigned(JSONObject profile, JSONObject resigned) {
        String tenant = text(resigned, "tenant_id");
        String profileTenant = text(profile, "tenant_id");
        boolean differentTenant = !tenant.isEmpty() && !profileTenant.isEmpty() && !tenant.equals(profileTenant);
        if (tenant.isEmpty()) tenant = profileTenant;
        String company = text(resigned, "company");
        if (company.isEmpty() && !differentTenant) company = text(profile, "company");
        String formerDepartment = text(resigned, "department");
        boolean hasDifferentDepartment = !formerDepartment.isEmpty()
                && !formerDepartment.equals(text(profile, "department"));
        JSONObject record = profile == null || differentTenant || hasDifferentDepartment ? resigned : profile;
        return forRecord(record, tenant, company);
    }

    private static String text(JSONObject record, String field) {
        return record == null ? "" : record.optString(field, "").trim();
    }

    /**
     * 若某记录当前只有 1 级末级部门名（如离职或旧档迁入），且该名称在对应企业的 organization_tree 中
     * 唯一命中某个部门节点，则自动反补为完整多级路径；遇同名歧义部门保持原 1 级不猜测。
     */
    String resolveDisplayDepartment(String rawDepartment, String tenant) {
        String raw = ProfileBulk.clean(rawDepartment);
        if (raw.isEmpty() || raw.indexOf('/') >= 0) return raw;
        if ("1".equals(tenant)) tenant = "";
        Directory directory = directories.get(tenant);
        if (directory == null) {
            JSONObject nodes = departmentsByTenant == null ? null : departmentsByTenant.get(tenant);
            if (nodes == null && tenant.isEmpty() && departmentsByTenant != null && departmentsByTenant.size() == 1) {
                nodes = departmentsByTenant.values().iterator().next();
            }
            directory = new Directory(nodes);
            directories.put(tenant, directory);
        }
        StringBuilder out = new StringBuilder();
        for (String part : raw.split("[;；]")) {
            String leaf = part.trim();
            if (leaf.isEmpty()) continue;
            String enriched = directory.uniqueFullPathForLeaf(leaf);
            String chosen = (enriched != null && !enriched.isEmpty()) ? enriched : leaf;
            if (out.length() > 0) out.append(" ; ");
            out.append(chosen);
        }
        return out.length() > 0 ? out.toString() : raw;
    }

    private List<Segment> forRecord(JSONObject record, String tenant, String company) {
        if ("1".equals(tenant)) tenant = "";
        if (!ProfileBulk.isValidCompany(company)) company = "";
        String companyKey = ArchiveScope.validId(tenant) ? "tenant:" + tenant : "company:" + company;
        if (company.isEmpty()) {
            company = ArchiveScope.validId(tenant) ? "企业 …" + tenant.substring(Math.max(0, tenant.length() - 4))
                    : "未归属企业";
        }
        Directory directory = directories.get(tenant);
        if (directory == null) {
            directory = new Directory(departmentsByTenant.get(tenant));
            directories.put(tenant, directory);
        }
        List<Segment> result = new ArrayList<>();
        result.add(new Segment(companyKey, company));
        List<Segment> department = record == null ? Collections.<Segment>emptyList() : directory.departmentFor(record);
        if (department.isEmpty()) result.add(new Segment("unassigned", "未归档部门"));
        else result.addAll(department);
        return result;
    }

    private static final class Directory {
        private static final int MAX_DEPTH = 40;
        private final JSONObject nodes;
        private final Map<String, String> pathIds = new HashMap<>();
        private final Map<String, String> nameIds = new HashMap<>();
        private final Map<String, List<Segment>> resolved = new HashMap<>();

        Directory(JSONObject nodes) {
            this.nodes = nodes;
            if (nodes == null) return;
            for (Iterator<String> keys = nodes.keys(); keys.hasNext();) {
                String id = keys.next();
                JSONObject node = nodes.optJSONObject(id);
                if (node == null) continue;
                index(pathIds, node.optString("path").trim(), id);
                index(nameIds, node.optString("name").trim(), id);
            }
        }

        private static void index(Map<String, String> index, String label, String id) {
            if (label.isEmpty()) return;
            index.put(label, index.containsKey(label) ? "" : id);
        }

        List<Segment> departmentFor(JSONObject profile) {
            List<Segment> best = Collections.emptyList();
            JSONArray ids = profile.optJSONArray("department_ids");
            if (ids != null) {
                for (int i = 0; i < ids.length(); i++) best = prefer(best, pathForId(ids.optString(i)));
            }
            if (!best.isEmpty()) return best;

            JSONArray paths = profile.optJSONArray("department_paths");
            if (paths != null) {
                for (int i = 0; i < paths.length(); i++) best = prefer(best, pathForText(paths.optString(i)));
            }
            if (!best.isEmpty()) return best;
            for (String text : profile.optString("department", "").split("[;；]")) {
                best = prefer(best, pathForText(text));
            }
            return best;
        }

        private List<Segment> pathForId(String id) {
            if (nodes == null || id == null || id.isEmpty()) return Collections.emptyList();
            List<Segment> path = resolved.get(id);
            if (path != null) return path;
            path = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            String next = id;
            while (!next.isEmpty() && visited.size() < MAX_DEPTH && visited.add(next)) {
                JSONObject node = nodes.optJSONObject(next);
                if (node == null) break;
                String name = node.optString("name").trim();
                if (ProfileBulk.isPrintableText(name)) path.add(new Segment("id:" + next, name));
                String parent = node.optString("parent_id", "").trim();
                if (nodes.optJSONObject(parent) == null) parent = node.optString("ref_parent_id", "").trim();
                next = parent;
            }
            Collections.reverse(path);
            resolved.put(id, path);
            return path;
        }

        String uniqueFullPathForLeaf(String leafName) {
            if (nodes == null || leafName == null || leafName.isEmpty() || leafName.indexOf('/') >= 0) return "";
            String uniqueId = nameIds.get(leafName);
            if (uniqueId == null || uniqueId.isEmpty()) return "";
            List<Segment> segs = pathForId(uniqueId);
            if (segs.size() <= 1) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segs.size(); i++) {
                if (i > 0) sb.append('/');
                sb.append(segs.get(i).label);
            }
            return sb.toString();
        }

        private List<Segment> pathForText(String raw) {
            String text = raw.trim();
            if (text.isEmpty()) return Collections.emptyList();
            List<Segment> known = pathForId(pathIds.get(text));
            if (known.isEmpty() && text.indexOf('/') < 0) known = pathForId(nameIds.get(text));
            if (!known.isEmpty()) return known;
            List<Segment> path = new ArrayList<>();
            for (String part : text.split("/", MAX_DEPTH)) {
                String label = part.trim();
                if (ProfileBulk.isPrintableText(label)) path.add(new Segment("name:" + label, label));
            }
            return path;
        }

        private static List<Segment> prefer(List<Segment> best, List<Segment> path) {
            if (path.size() != best.size()) return path.size() > best.size() ? path : best;
            if (path.isEmpty()) return best;
            String key = path.get(path.size() - 1).key;
            return key.compareTo(best.get(best.size() - 1).key) < 0 ? path : best;
        }
    }
}
