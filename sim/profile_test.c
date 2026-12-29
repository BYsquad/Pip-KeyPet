#include "profile.h"
#include <assert.h>
#include <string.h>

int main(void)
{
    assert(PROFILE_LINKS == 4);
    for (int mask = 0; mask < 16; ++mask) {
        int n = 0;
        for (int slot = 0; slot < PROFILE_LINKS; ++slot) {
            profile_link_t *row = &profile.link[slot];
            if (mask == 0) assert(!row->url[0]);
            strcpy(row->url, mask & (1 << slot) ? "https://example.org" : "");
        }
        for (int slot = 0; slot < PROFILE_LINKS; ++slot)
            if (mask & (1 << slot)) assert(profile_link(n++) == &profile.link[slot]);
        assert(profile_links() == n + 1);
        assert(!strcmp(profile_link(n)->url, "https://bysquad.github.io/Pip-KeyPet/"));
    }
}
