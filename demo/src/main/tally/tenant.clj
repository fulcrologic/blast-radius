(ns tally.tenant
  "The current tenant, carried in a dynamic var for the length of a request.")

(def ^:dynamic *tenant* nil)

(defn with-tenant
  [tenant f]
  (binding [*tenant* (select-keys tenant [:tenant/id :tenant/name])]
    (f)))

(defn tenant-id
  []
  (:tenant/id *tenant*))

(defn scoped
  "Adds the tenant to a tx map."
  [m]
  (assoc m :tenant/id (tenant-id)))
