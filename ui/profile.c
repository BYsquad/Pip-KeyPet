#include "profile.h"
#include "doodle.h"
#include <string.h>

static const profile_link_t project = {"GitHub Pages", "Pip-KeyPet", "https://" PROJECT_SITE};
profile_t profile = {
    .first = "Твоё",
    .last = "Имя",
    .org = "KeyPet",
};
int profile_rev = 1;

int profile_links(void)
{
    int n = 1; /* immutable project page, outside the persisted slots */
    for (int i = 0; i < PROFILE_LINKS; i++) n += profile.link[i].url[0] != 0;
    return n;
}

const profile_link_t *profile_link(int i)
{
    for (int k = 0; k < PROFILE_LINKS; k++)
        if (profile.link[k].url[0] && i-- == 0) return &profile.link[k];
    return &project;
}

int profile_brand(const char *url)
{
    if (strstr(url, "t.me/") || strstr(url, "telegram.me/")) return BRAND_TELEGRAM;
    if (strstr(url, "instagram.com/")) return BRAND_INSTAGRAM;
    return BRAND_NONE;
}

void profile_changed(void) { profile_rev++; }
